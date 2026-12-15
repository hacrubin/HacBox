# HacBox Desktop

Cross-platform desktop client for **Windows** and **macOS**, powered by `sing-box`.

See the root [README](../README.md) ([English](../README.en.md)) for full features and downloads.

## Local Development

Prerequisites: **Node.js 22+**, **Go 1.26+**.

```bash
cd desktop
npm install
npm run build:icons
npm run build:core
npm run dev
```

## Packaging

```bash
# Windows (MSI + Portable ZIP)
npm run dist:win

# macOS (DMG + ZIP)
npm run dist:mac
```
