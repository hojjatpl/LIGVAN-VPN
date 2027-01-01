package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestWriteFileAtomic0600(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "sub", "state.json")
	if err := writeFileAtomic0600(path, []byte(`{"a":1}`)); err != nil {
		t.Fatal(err)
	}
	b, err := os.ReadFile(path)
	if err != nil || string(b) != `{"a":1}` {
		t.Fatalf("content %q err %v", b, err)
	}
	st, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if st.Mode().Perm() != 0600 {
		t.Fatalf("perm %o want 600", st.Mode().Perm())
	}
	// Overwrite keeps 0600 and leaves no temp behind.
	if err := writeFileAtomic0600(path, []byte(`{"a":2}`)); err != nil {
		t.Fatal(err)
	}
	entries, _ := os.ReadDir(filepath.Dir(path))
	if len(entries) != 1 {
		t.Fatalf("leftover files: %v", entries)
	}
}
