# third_party

Native tools that CI cross-compiles for arm64 and packages into `app/src/main/jniLibs/arm64-v8a/`:

- `unarc/` – FreeArc unpacker (`libunarc.so`)
- `srep/` – optional `srep` decompressor (`libsrep.so`)
- `lzma/` – LZMA/LZMA2 decoder wrapper (`libgilzma.so`)
- `simcab/` – Smart Install Maker CAB extractor on top of libmspack (`libsimcab.so`)

See `../THIRD_PARTY.md` for licenses.
