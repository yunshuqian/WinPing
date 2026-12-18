package ws

import "testing"

func TestListenAddressSupportsIPv6AndDualStack(t *testing.T) {
	cases := map[string]string{
		"":             ":8870",
		"0.0.0.0":      "0.0.0.0:8870",
		"fd00::1":      "[fd00::1]:8870",
		"fe80::1%WLAN": "[fe80::1%WLAN]:8870",
	}
	for host, expected := range cases {
		if actual := listenAddress(host, 8870); actual != expected {
			t.Errorf("listenAddress(%q) = %q, want %q", host, actual, expected)
		}
	}
}
