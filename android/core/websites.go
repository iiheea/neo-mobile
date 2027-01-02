package main

import (
	"archive/zip"
	"bytes"
	"compress/flate"
	_ "embed"
	"encoding/binary"
	"hash/crc32"
	"io"
	"os"
	"runtime"
	"sort"
	"strings"
	"sync"
)

// Only the sparse directory lives in the executable. Touching even one
// embedded string per lookup used to fault in most of a 21 MB mapping.
//
//go:embed routes/web.idx
var webIndex string

const webEntry = 12

// Directory entry: key offset, payload offset and checksum of the decoded
// block. The sentinel holds the ends and the APK entry's checksum instead.
func webOffsets(i int) (int, int, uint32) {
	b := webIndex[i*webEntry : (i+1)*webEntry]
	return int(binary.LittleEndian.Uint32([]byte(b[:4]))),
		int(binary.LittleEndian.Uint32([]byte(b[4:8]))),
		binary.LittleEndian.Uint32([]byte(b[8:]))
}

func webBlocks() int {
	first, _, _ := webOffsets(0)
	return first/webEntry - 1
}

// A worker uses a single read-only descriptor for its lifetime. Never copy
// the payload into app storage. An absent, damaged or mismatched asset just
// leaves the existing address-based path in charge.
func apkWebData(file *os.File) io.ReaderAt {
	info, err := file.Stat()
	if err != nil {
		return nil
	}
	z, err := zip.NewReader(file, info.Size())
	if err != nil {
		return nil
	}
	_, end, sum := webOffsets(webBlocks())
	for _, entry := range z.File {
		if entry.Name != "assets/sites.rainweb" {
			continue
		}
		start, err := entry.DataOffset()
		if err != nil || entry.Method != zip.Store || entry.CRC32 != sum ||
			entry.UncompressedSize64 != uint64(end) || entry.CompressedSize64 != uint64(end) ||
			start < 0 || start > info.Size()-int64(end) {
			return nil
		}
		return io.NewSectionReader(file, start, int64(end))
	}
	return nil
}

var webData = sync.OnceValue(func() io.ReaderAt {
	path := os.Getenv("RAIN_APK")
	if runtime.GOOS != "android" && path == "" {
		// Standalone core tests run from the core directory.
		file, err := os.Open("../app/src/main/assets/sites.rainweb")
		if err != nil {
			return nil
		}
		return file
	}
	file, err := os.Open(path)
	if err != nil {
		return nil
	}
	data := apkWebData(file)
	if data == nil {
		file.Close()
	}
	return data
})

// Four independent readers, each with four decoded blocks. Memory is
// bounded by the cache dimensions, irrespective of the number of hosts.
type webBlock struct {
	id, length int
	buf        [8192 + 1]byte
}
type webReader struct {
	mu      sync.Mutex
	next    int
	blocks  [4]webBlock
	raw     [4096]byte
	src     bytes.Reader
	decoder io.ReadCloser
}

var webReaders [4]webReader

// Caller holds this reader's lock until it is done with the returned slice.
func (r *webReader) read(data io.ReaderAt, id int) []byte {
	for i := range r.blocks {
		b := &r.blocks[i]
		if b.length != 0 && b.id == id {
			return b.buf[:b.length]
		}
	}
	_, lo, sum := webOffsets(id)
	_, hi, _ := webOffsets(id + 1)
	if hi <= lo || hi-lo > len(r.raw) {
		return nil
	}
	src := r.raw[:hi-lo]
	if n, err := data.ReadAt(src, int64(lo)); err != nil || n != len(src) {
		return nil
	}
	r.src.Reset(src)
	if r.decoder == nil {
		r.decoder = flate.NewReader(&r.src)
	} else if r.decoder.(flate.Resetter).Reset(&r.src, nil) != nil {
		return nil
	}
	b := &r.blocks[r.next]
	b.length = 0
	// A spare byte distinguishes the largest valid block from overflow.
	n, err := io.ReadFull(r.decoder, b.buf[:])
	if r.decoder.Close() != nil || err != io.ErrUnexpectedEOF || r.src.Len() != 0 ||
		n == 0 || b.buf[n-1] != '\n' || crc32.ChecksumIEEE(b.buf[:n]) != sum {
		return nil
	}
	b.id, b.length = id, n
	r.next = (r.next + 1) % len(r.blocks)
	return b.buf[:n]
}

func listedWebsite(host string) bool {
	if host == "" || len(host) > 254 {
		return false
	}
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	blocks := webBlocks()
	i := sort.Search(blocks, func(k int) bool {
		lo, _, _ := webOffsets(k)
		hi, _, _ := webOffsets(k + 1)
		return webIndex[lo:hi] >= host
	})
	if i == blocks || host == "" {
		return false
	}
	data := webData()
	if data == nil {
		return false
	}
	r := &webReaders[i%len(webReaders)]
	r.mu.Lock()
	defer r.mu.Unlock()
	for rows := r.read(data, i); len(rows) != 0; {
		j := bytes.IndexByte(rows, '\n')
		if j < 0 || string(rows[:j]) >= host {
			return j >= 0 && string(rows[:j]) == host
		}
		rows = rows[j+1:]
	}
	return false
}
