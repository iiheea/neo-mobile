package main

// Host tests use file.Sync before Rename. Directory fsync is Android-only.
func syncPoolDir(string) error { return nil }
