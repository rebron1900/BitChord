# Vendored Oboe

Oboe 1.11.0 core source (`include/`, `src/`, `CMakeLists.txt`, `LICENSE`), Apache-2.0.
The full upstream repository archive is much larger because it includes samples and
tests; only the library core needed by `bitchord_exclusive` is vendored here so native
builds do not depend on fetching a 54 MB GitHub archive. When this directory is
absent, `app/src/main/cpp/CMakeLists.txt` falls back to FetchContent for the same
pinned release and SHA-256.
