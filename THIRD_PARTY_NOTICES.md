# Third-Party Notices

SnapVision's own source is licensed under the MIT License. It depends on separate projects with their own licenses. This file is a summary, not legal advice; verify exact versions and license texts before redistributing binaries.

## Gateway runtime

| Component | Typical license / obligation |
|---|---|
| PyAV (`av`) | BSD-style; wheels may bundle FFmpeg libraries. FFmpeg license depends on build configuration (often LGPL-2.1+); retain notices and provide relinking/source rights where applicable. |
| FFmpeg (via PyAV) | LGPL/GPL depending on compiled features; codec patent rights are separate. |
| Pillow | HPND License. |
| NumPy | BSD-3-Clause. |
| FastAPI | MIT. |
| Uvicorn | BSD-3-Clause. |

The SnapVision wheel contains only project code/static assets; `pip` installs dependencies from their own distributions.

## Optional developer/legacy tooling

OpenCV (Apache-2.0), Playwright (Apache-2.0), pytest (MIT) and similar tools may be installed by developers but are not required for the gateway runtime. Tk/ImageTk belongs to the Python/Tcl/Tk distribution and is no longer required by the headless gateway.

## Android

The app uses Android platform APIs and the Gradle wrapper (Apache-2.0). H.264 encoding/decoding may involve third-party standard-essential patents. An open-source software license does not grant patent licenses for codec standards; assess jurisdiction and distribution model with qualified counsel.
