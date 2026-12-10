# Third-party components

| Component | Location | License |
|---|---|---|
| FreeArc `unarc` (based on [andyvand/freearc_src](https://github.com/andyvand/freearc_src), with AES-256/CTR + password patch) and its bundled codecs (GRZip, MM/TTA, Tornado, …) | `third_party/unarc` | GPL (files state "version 2 or later") / LGPL 2.1 for some parts – see headers in each source file |
| SREP decompressor | `third_party/srep` | see headers in the sources |
| LZMA SDK (LzmaDec, Lzma2Dec) by Igor Pavlov | `third_party/lzma` | Public domain |
| libmspack by Stuart Caie | `third_party/simcab` (all files except `simcab.c`) | GNU LGPL 2.1 (`third_party/simcab/LICENSE-libmspack.txt`) |
| `simcab.c` (GameInstaller) | `third_party/simcab/simcab.c` | GPL-3.0-or-later (like the rest of the project) |

Smart Install Maker and Inno Setup container layouts were implemented from publicly documented behaviour of
[Binary Refinery](https://github.com/binref/refinery) (`xtsim`) and [innoextract](https://constexpr.org/innoextract/).
