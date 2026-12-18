package app

import "testing"

func TestAutoStartCommand(t *testing.T) {
	got := autoStartCommand(`C:\Program Files\WinPing\WinPing.exe`)
	want := `"C:\Program Files\WinPing\WinPing.exe" -autostart`
	if got != want {
		t.Fatalf("autoStartCommand = %q, want %q", got, want)
	}
}
