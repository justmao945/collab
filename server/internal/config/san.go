package config

import (
	"net"
	"net/url"
	"os"
	"sort"
	"strings"
)

func certificateDNSNames(origin, listen, serverName string) []string {
	set := map[string]bool{"localhost": true}
	addHost := func(host string) {
		if host == "" {
			return
		}
		if ip := net.ParseIP(host); ip != nil {
			return
		}
		if h := normalizeDNSName(host); h != "" {
			set[h] = true
		}
	}
	if u, err := url.Parse(origin); err == nil {
		addHost(u.Hostname())
	}
	if host, _, err := net.SplitHostPort(listen); err == nil {
		addHost(host)
	}
	addHost(serverName)
	if h, err := os.Hostname(); err == nil {
		addHost(h)
	}
	out := make([]string, 0, len(set))
	for h := range set {
		out = append(out, h)
	}
	sort.Strings(out)
	return out
}

func certificateIPs(origin, listen string) []net.IP {
	set := map[string]net.IP{
		"127.0.0.1": net.ParseIP("127.0.0.1"),
		"::1":       net.ParseIP("::1"),
	}
	addHost := func(host string) {
		if host == "" {
			return
		}
		ip := net.ParseIP(host)
		if ip == nil {
			ips, err := net.LookupIP(host)
			if err != nil {
				return
			}
			for _, resolved := range ips {
				if resolved != nil {
					set[resolved.String()] = resolved
				}
			}
			return
		}
		set[ip.String()] = ip
	}
	if u, err := url.Parse(origin); err == nil {
		addHost(u.Hostname())
	}
	if host, _, err := net.SplitHostPort(listen); err == nil {
		addHost(host)
	}
	keys := make([]string, 0, len(set))
	for k := range set {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	out := make([]net.IP, 0, len(keys))
	for _, k := range keys {
		out = append(out, set[k])
	}
	return out
}

func normalizeDNSName(name string) string {
	name = strings.ToLower(strings.TrimSuffix(strings.TrimSpace(name), "."))
	if len(name) == 0 || len(name) > 253 || net.ParseIP(name) != nil {
		return ""
	}
	for _, r := range name {
		if !(r >= 'a' && r <= 'z') && !(r >= '0' && r <= '9') && r != '-' && r != '.' {
			return ""
		}
	}
	return name
}
