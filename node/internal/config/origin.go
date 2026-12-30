package config

import (
	"errors"
	"fmt"
	"net"
	"sort"
)

// LANIPv4Candidates returns every current suitable LAN IPv4 address: interface
// up, address not loopback/link-local/unspecified. It never guesses between
// multiple interfaces; the caller must fail and ask for an explicit listen IP.
func LANIPv4Candidates() ([]string, error) {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil, err
	}
	seen := map[string]bool{}
	out := []string{}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, addr := range addrs {
			var ip net.IP
			switch v := addr.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			ip4 := ip.To4()
			if ip4 == nil || ip4.IsLoopback() || ip4.IsLinkLocalUnicast() || ip4.IsUnspecified() {
				continue
			}
			s := ip4.String()
			if !seen[s] {
				seen[s] = true
				out = append(out, s)
			}
		}
	}
	sort.Strings(out)
	return out, nil
}

// DeriveLANEndpoint computes the ws://HOST:PORT LAN endpoint from the
// configured listen address. A specific listen host is used verbatim (IPv6
// bracketed with port). A wildcard listen requires exactly one suitable current
// LAN IPv4 candidate. The URL carries no path; the app appends /n/<nodeId>.
func DeriveLANEndpoint(listen string, candidates func() ([]string, error)) (string, error) {
	host, port, err := net.SplitHostPort(listen)
	if err != nil {
		return "", fmt.Errorf("listen must be host:port: %w", err)
	}
	wildcard := host == ""
	if !wildcard {
		if ip := net.ParseIP(host); ip != nil && ip.IsUnspecified() {
			wildcard = true
		}
	}
	if wildcard {
		if candidates == nil {
			candidates = LANIPv4Candidates
		}
		ips, err := candidates()
		if err != nil {
			return "", fmt.Errorf("list LAN IPv4 addresses: %w", err)
		}
		if len(ips) == 0 {
			return "", errors.New("no suitable non-loopback LAN IPv4 address found; set listen to a specific LAN IP in config.json")
		}
		if len(ips) > 1 {
			return "", fmt.Errorf("multiple suitable LAN IPv4 addresses found (%v); set listen to one specific LAN IP in config.json", ips)
		}
		host = ips[0]
	}
	return "ws://" + net.JoinHostPort(host, port), nil
}

// CanonicalPath resolves an existing path to its cleaned canonical form.
func CanonicalPath(path string) (string, error) {
	return canonicalExistingDir(path, "path")
}
