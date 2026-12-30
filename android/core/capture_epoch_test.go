package main

import (
	"strings"
	"sync"
	"testing"
)

func TestCaptureLossStaysInItsEpoch(t *testing.T) {
	for i := range 100 {
		o := newObserver("op", 0, 1, 10)
		a := sample{event: &observation{epoch: 10}, state: "first"}
		for range cap(o.queue) + 200 {
			o.publish(a)
		}
		if o.overflow.Load() != 200 {
			t.Fatal("loss fixture")
		}
		var wg sync.WaitGroup
		for range 8 {
			wg.Add(1)
			go func() {
				defer wg.Done()
				for range 100 {
					o.publish(a)
				}
			}()
		}
		o.setDetails(11)
		wg.Wait()
		b := sample{event: &observation{epoch: 11}, state: "first"}
		for range 10 {
			o.publish(b)
		}
		o.setDetails(11) // an acknowledgement retry is not a new capture
		var output strings.Builder
		o.status(&output)
		if output.String() != "gap 11 10\n" {
			t.Fatalf("round %d old losses reported in new log: %q", i, output.String())
		}
		for range 15 {
			o.publish(b)
		}
		o.setDetails(0)
		output.Reset()
		o.status(&output)
		if output.Len() != 0 {
			t.Fatalf("disabled capture retained losses: %q", output.String())
		}
	}
	t.Log("100 capture changes, 800 concurrent publishes per round, 0 stale losses")
}
