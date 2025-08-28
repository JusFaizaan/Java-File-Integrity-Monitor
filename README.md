# Java File Integrity Monitor

A simple dependency free file integrity tool in Java (JDK 8+).
It builds a SHA-256 baseline (TSV) for all files under a directory, then lets you verify changes or watch for live updates.
Can be used in CLI but also includes a GUI.


## Features

- Create a baseline of all regular files (recursive)
- Verify once to report [NEW], [MODIFIED], [DELETED]
- Watch mode (recursive) using WatchService with live logs
- Simple, human-readable TSV baseline you can diff/commit
- Pure standard library (no external dependencies)
- Optional GUI: pick a folder & baseline file, see live events

## How It Works

- Walks the tree and hashes files with SHA-256
- Stores relative/path to hash in a TSV baseline
- Verify: rehashes current files and compares to baseline
- Watch: registers all subdirectories and reacts to CREATE, MODIFY, DELETE
- Renames usually appear as delete

## Requirements 

- JDK 8+ 

## Commands 

- Build: javac FileIntegrityMonitor.java FileIntegrityMonitorGUI.java
- Run GUI: java FileIntegrityMonitorGUI
- CLI initalise baseline: java FileIntegrityMonitor init <directory> [baseline.tsv]
- CLI verify: java FileIntegrityMonitor verify <directory> [baseline.tsv]
- CLI Watch: java FileIntegrityMonitor watch  <directory> [baseline.tsv]


