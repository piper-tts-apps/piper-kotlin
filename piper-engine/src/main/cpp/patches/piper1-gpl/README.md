# piper1-gpl patches

`third-party/piper1-gpl` is a pristine upstream checkout (see
`scripts/fetch-native-deps.sh`). Android-port fixes to the vendored C++
live here as patch files and are applied at CMake configure time
(`piper-engine/src/main/cpp/CMakeLists.txt`, idempotent via a marker
check), so a fresh `fetch-native-deps.sh` clone still builds correctly.

## Patches

- `0001-espeak-refcount-no-throw-create.patch`
  - Generated against piper1-gpl `404aefe` (Sep 2026); regenerated against `74ac24e` (Oct 2026, PR #341 merge) - hunks moved to the new create/session code, which now also covers the split encoder/decoder session creation in the no-throw wrap.
  - espeak-ng is process-global, but `piper_free()` called
    `espeak_Terminate()` per synthesizer. With several live synthesizers
    (one per `PiperEngine`) freeing one engine killed espeak for the whole
    process - later syntheses silently produced nothing, and a second
    terminate (or a failed re-init, whose `exit(1)` path fires when
    `DONT_EXIT` is unset) crashed the process. The patch shares espeak
    through a refcount: initialize once, terminate when the last
    synthesizer is freed.
  - Also stops C++ exceptions escaping the C API: `json::parse` and
    `Ort::Session` failures return `nullptr` (Kotlin raises
    `PiperException`) instead of aborting through JNI.

- `0002-ort-intraop-threads-from-cpu-count.patch`
  - Generated against piper1-gpl `404aefe` (Sep 2026); regenerated against `74ac24e` (Oct 2026, PR #341 merge) - hunks moved to the new create/session code, which now also covers the split encoder/decoder session creation in the no-throw wrap.
  - Upstream hard-codes `SetIntraOpNumThreads(1)`, leaving 7 of 8 cores
    idle on e.g. a Galaxy A13 - one sentence took 7-10 s to synthesize,
    slower than realtime. The patch appends an `ort_intra_op_num_threads`
    field to `piper_create_options` (end of struct, gated by `struct_size`
    per upstream's own versioning rule) and uses it for
    `SetIntraOpNumThreads`. Inter-op stays 1, execution stays sequential.
    The Android JNI layer fills the field from `OnnxThreadPolicy`
    (device CPU count, capped at 8); unset callers keep the default of 1.

- `0003-ort-graph-opt-level-from-caller.patch` (perf spike, Oct 2026)
  - Generated against piper1-gpl `404aefe` + patches 0001-0002.
  - Upstream hard-codes `ORT_ENABLE_BASIC` graph optimization. The patch
    appends an `ort_graph_opt_all` field to `piper_create_options`
    (after `ort_intra_op_num_threads`, gated by `struct_size`) and uses
    `ORT_ENABLE_ALL` when it is non-zero, BASIC otherwise. The Android
    JNI layer fills the field from `OnnxGraphOptPolicy`. Purpose of the
    spike: A/B BASIC vs ALL on weak hardware (synthesis RTF, voice-load
    time, and INT8 correctness) before deciding whether ALL should ship.

If the pinned piper1-gpl SHA moves, regenerate: apply manually in a
scratch checkout, `git diff` it back out, and replace this file. The CMake
hook fails the build loudly if a patch no longer applies.
