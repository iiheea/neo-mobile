package main

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/url"
	"strconv"
	"strings"
)

type fields = map[string]any

func text(n fields, keys ...string) string {
	for _, k := range keys {
		if v, ok := n[k]; ok && v != nil {
			switch v.(type) {
			case string, int, float64, json.Number:
				if s := fmt.Sprint(v); s != "" {
					return s
				}
			}
		}
	}
	return ""
}
func flag(v any) bool { return v == true || v == "1" || v == "true" || v == float64(1) }
func decode(s string) string {
	b, err := base64.RawStdEncoding.DecodeString(strings.NewReplacer("-", "+", "_", "/").Replace(strings.TrimRight(s, "=")))
	if err != nil {
		return ""
	}
	return string(b)
}

// Share links and saved Clash-format nodes are data, never complete box configs.
func share(raw string) (fields, error) {
	if strings.ContainsAny(raw, "\r\n\x00") {
		return nil, invalid
	}
	raw, _, _ = strings.Cut(raw, "#")
	scheme, body, ok := strings.Cut(raw, "://")
	if !ok {
		return nil, invalid
	}
	scheme = strings.ToLower(scheme)
	if scheme == "vmess" && !strings.Contains(body, "@") {
		var v fields
		if json.Unmarshal([]byte(decode(body)), &v) != nil {
			return nil, invalid
		}
		return fields{"type": "vmess", "server": v["add"], "port": v["port"], "uuid": v["id"], "alterId": v["aid"], "cipher": v["scy"], "network": v["net"], "tls": v["tls"] == "tls", "sni": v["sni"], "host": v["host"], "path": v["path"], "serviceName": v["path"], "client-fingerprint": v["fp"], "alpn": v["alpn"]}, nil
	}
	if scheme == "ss" && !strings.Contains(body, "@") {
		decoded := decode(strings.TrimSuffix(body, "/"))
		auth, h, ok := strings.Cut(decoded, "@")
		if !ok {
			return nil, invalid
		}
		raw = "ss://" + base64.RawURLEncoding.EncodeToString([]byte(auth)) + "@" + h
	}
	u, err := url.Parse(raw)
	// SOCKS and HTTP may be anonymous, and Hysteria v1 carries auth in
	// the query. Other URI schemes must still provide their user field.
	if err != nil || (u.User == nil && scheme != "socks" && scheme != "socks5" && scheme != "http" && scheme != "hysteria") {
		return nil, invalid
	}
	q, err := url.ParseQuery(u.RawQuery)
	if err != nil {
		return nil, invalid
	}
	for _, values := range q {
		if len(values) != 1 {
			return nil, invalid
		}
	}
	user := u.User.Username()
	password, hasPassword := u.User.Password()
	n := fields{"type": scheme, "server": u.Hostname(), "port": u.Port(), "sni": q.Get("sni"), "client-fingerprint": q.Get("fp"), "alpn": q.Get("alpn"), "flow": q.Get("flow"), "network": q.Get("type"), "path": q.Get("path"), "host": q.Get("host"), "serviceName": q.Get("serviceName"), "tls": q.Get("security") == "tls" || q.Get("security") == "reality"}
	if q.Get("security") == "reality" || q.Get("pbk") != "" {
		if q.Get("pbk") == "" {
			return nil, invalid
		}
		n["reality-opts"] = fields{"public-key": q.Get("pbk"), "short-id": q.Get("sid")}
	}
	switch scheme {
	case "vless", "vmess":
		n["uuid"] = user
		if q.Get("encryption") != "" && q.Get("encryption") != "none" {
			return nil, invalid
		}
		switch q.Get("security") {
		case "", "tls", "reality", "none":
		default:
			return nil, invalid
		}
	case "trojan", "anytls", "hy2", "hysteria2":
		n["password"] = user
		if hasPassword {
			n["password"] = user + ":" + password
		}
		n["obfs"] = q.Get("obfs")
		n["obfs-password"] = q.Get("obfs-password")
		n["ports"] = q.Get("mport")
	case "tuic":
		n["uuid"] = user
		n["password"] = password
		n["congestion-controller"] = q.Get("congestion_control")
		n["udp-relay-mode"] = q.Get("udp_relay_mode")
	case "hysteria":
		n["auth-str"] = q.Get("auth")
		n["up"] = q.Get("upmbps")
		n["down"] = q.Get("downmbps")
		n["sni"] = q.Get("peer")
	case "ss":
		if !hasPassword {
			user, password, hasPassword = strings.Cut(decode(user), ":")
		}
		if !hasPassword {
			return nil, invalid
		}
		n["cipher"] = user
		n["password"] = password
		n["plugin"], n["plugin_options"], _ = strings.Cut(q.Get("plugin"), ";")
	case "socks", "socks5", "http":
		n["username"] = user
		n["password"] = password
	default:
		return nil, invalid
	}
	return n, nil
}

func transport(n fields) (fields, error) {
	kind := text(n, "network")
	opts, _ := n[kind+"-opts"].(fields)
	if v, ok := n["transport"].(fields); ok {
		kind = text(v, "type")
		opts = v
	}
	path, host := text(opts, "path"), text(opts, "host")
	if path == "" {
		path = text(n, "path")
	}
	if host == "" {
		host = text(n, "host")
	}
	tr := fields{"type": kind}
	switch kind {
	case "", "tcp":
		return nil, nil
	case "ws", "httpupgrade", "http", "h2":
		if kind == "h2" {
			tr["type"] = "http"
		}
		tr["path"] = path
		if headers, ok := opts["headers"].(fields); ok {
			tr["headers"] = headers
			if host == "" {
				host = text(headers, "Host", "host")
			}
		}
		if kind == "ws" {
			if tr["headers"] == nil && host != "" {
				tr["headers"] = fields{"Host": host}
			}
			for _, k := range []string{"max_early_data", "early_data_header_name"} {
				if opts[k] != nil {
					tr[k] = opts[k]
				}
			}
		} else if v, ok := opts["host"].([]any); ok {
			tr["host"] = v
		} else if host != "" {
			tr["host"] = host
		}
	case "grpc":
		name := text(opts, "grpc-service-name", "service_name")
		if name == "" {
			name = text(n, "serviceName")
		}
		tr["service_name"] = name
	case "quic":
	default:
		return nil, invalid
	}
	return tr, nil
}

// Reconstruct a single allowlisted outbound. Never forward paths, listeners,
// providers, detours, root certificates or flags that disable verification.
func outbound(raw string) (result fields, err error) {
	defer func() {
		if recover() != nil {
			result = nil
			err = invalid
		}
	}()
	if len(raw) == 0 || len(raw) > 65536 {
		return nil, invalid
	}
	var n fields
	if raw[0] == '{' {
		err = json.Unmarshal([]byte(raw), &n)
	} else {
		n, err = share(raw)
	}
	if err != nil {
		return nil, invalid
	}
	host := text(n, "server")
	port, e := strconv.Atoi(text(n, "port", "server_port"))
	if host == "" || strings.ContainsAny(host, "/\\@\t\r\n %") || e != nil || port < 1 || port > 65535 {
		return nil, invalid
	}
	kind := text(n, "type")
	switch kind {
	case "ss":
		kind = "shadowsocks"
	case "hy2":
		kind = "hysteria2"
	case "socks5":
		kind = "socks"
	}
	out := fields{"type": kind, "tag": "RainNode", "server": host, "server_port": port}
	set := func(key string, names ...string) {
		if v := text(n, names...); v != "" {
			out[key] = v
		}
	}
	tls := flag(n["tls"]) || n["reality-opts"] != nil
	switch kind {
	case "vmess", "vless", "trojan":
		if kind == "trojan" {
			tls = true
			set("password", "password")
		} else {
			set("uuid", "uuid")
			if out["uuid"] == nil {
				return nil, invalid
			}
			if kind == "vless" {
				set("flow", "flow")
				if v := text(n, "encryption"); v != "" && v != "none" {
					return nil, invalid
				}
			} else {
				set("security", "security", "cipher")
				if out["security"] == nil {
					out["security"] = "auto"
				}
				if v := text(n, "alterId", "alter_id"); v != "" {
					i, e := strconv.Atoi(v)
					if e != nil || i < 0 || i > 65535 {
						return nil, invalid
					}
					out["alter_id"] = i
				}
			}
			set("packet_encoding", "packet_encoding", "packet-encoding")
		}
		tr, e := transport(n)
		if e != nil {
			return nil, e
		}
		if tr != nil {
			out["transport"] = tr
		}
	case "shadowsocks":
		set("method", "method", "cipher")
		set("password", "password")
		if plugin := text(n, "plugin"); plugin != "" {
			switch plugin {
			case "obfs", "obfs-local":
				out["plugin"] = "obfs-local"
			case "v2ray-plugin":
				out["plugin"] = plugin
			default:
				return nil, invalid
			}
			opts := text(n, "plugin_options", "plugin_opts")
			if m, ok := n["plugin-opts"].(fields); ok {
				var args []string
				for _, k := range []string{"mode", "host", "path"} {
					if s := text(m, k); s != "" {
						key := k
						if out["plugin"] == "obfs-local" {
							if k == "mode" {
								key = "obfs"
							} else {
								key = "obfs-" + k
							}
						}
						args = append(args, key+"="+s)
					}
				}
				if flag(m["tls"]) {
					args = append(args, "tls")
				}
				opts = strings.Join(args, ";")
			}
			for _, v := range strings.Split(opts, ";") {
				k, _, _ := strings.Cut(v, "=")
				switch k {
				case "obfs", "obfs-host", "mode", "host", "path", "tls", "mux":
				default:
					return nil, invalid
				}
			}
			out["plugin_opts"] = opts
		}
	case "socks", "http":
		set("username", "username")
		set("password", "password")
		if kind == "socks" {
			out["version"] = "5"
		}
	case "anytls":
		tls = true
		set("password", "password")
	case "tuic":
		tls = true
		set("uuid", "uuid")
		set("password", "password")
		set("congestion_control", "congestion_control", "congestion-controller")
		set("udp_relay_mode", "udp_relay_mode", "udp-relay-mode")
	case "hysteria", "hysteria2":
		tls = true
		if kind == "hysteria" {
			set("auth_str", "auth-str", "auth_str")
			set("auth", "auth")
			set("obfs", "obfs")
		} else {
			set("password", "password")
			if o, ok := n["obfs"].(fields); ok {
				out["obfs"] = fields{"type": text(o, "type"), "password": text(o, "password")}
			} else if s := text(n, "obfs"); s != "" {
				out["obfs"] = fields{"type": s, "password": text(n, "obfs-password")}
			}
		}
		for _, k := range []string{"up", "down"} {
			if v := text(n, k+"_mbps", k); v != "" {
				i, e := strconv.Atoi(strings.TrimSpace(strings.TrimSuffix(strings.ToLower(v), "mbps")))
				if e != nil || i < 0 {
					return nil, invalid
				}
				out[k+"_mbps"] = i
			}
		}
		if ports := text(n, "ports"); ports != "" {
			out["server_ports"] = strings.Split(strings.ReplaceAll(ports, "-", ":"), ",")
		}
		if ports, ok := n["server_ports"].([]any); ok {
			out["server_ports"] = ports
		}
	default:
		return nil, invalid
	}
	if tls {
		opts := fields{"enabled": true}
		if s := text(n, "servername", "sni"); s != "" {
			opts["server_name"] = s
		}
		if names, ok := n["alpn"].([]any); ok {
			opts["alpn"] = names
		} else if s := text(n, "alpn"); s != "" {
			opts["alpn"] = strings.Split(s, ",")
		}
		fp := text(n, "client-fingerprint")
		if r, ok := n["reality-opts"].(fields); ok {
			if text(r, "public-key") == "" {
				return nil, invalid
			}
			opts["reality"] = fields{"enabled": true, "public_key": text(r, "public-key"), "short_id": text(r, "short-id")}
			if fp == "" {
				fp = "chrome"
			}
		}
		if fp != "" && fp != "none" && kind != "hysteria" && kind != "hysteria2" && kind != "tuic" {
			opts["utls"] = fields{"enabled": true, "fingerprint": fp}
		}
		out["tls"] = opts
	}
	return out, nil
}
