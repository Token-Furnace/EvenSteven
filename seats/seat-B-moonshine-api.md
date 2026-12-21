# SEAT BRIEF - lane sipcaptions (#834) proof - seat B: MOONSHINE 0.1.6 API USAGE SPEC

You are a free worker seat for the EvenSteven issue #834 lane `sipcaptions`, Moonshine x86_64 execution proof.

Run development over there, not on mobileTux: `es-ship run -- CMD` sends the project folder to the freest builder VM (pve2, pve-steveslaptop), runs CMD and returns output and results. Guide: /home/worf/development/android-worker-lab/es-ship/WHERE-TO-RUN.md .
Signing: build with es-ship, install with the deploy command; never touch a keystore or password, never sign by hand, never uninstall or clear data because of a signer mismatch: report it on the board (WHERE-TO-RUN.md, How to handle signing).

This is a READ-ONLY SOURCE-READING job: do not modify code, do not run builds, do not use the network.

## Input
- `mv-src.tar.gz`: the OFFICIAL published Java sources of `ai.moonshine:moonshine-voice:0.1.6` (Maven Central sources jar, MIT). Extract: `mkdir -p src && tar xzf mv-src.tar.gz -C src` - the Java files land under `src/mv-src/java/ai/moonshine/voice/`.

## Outcome I need from you
An EXACT, compile-ready usage spec for a plain Android instrumented test (JUnit4) that streams synthetic speech PCM into Moonshine and collects partial/final text. Answer every point with `file:line` citations from the attached sources:
1. Construction + load: exact constructor, `loadFromFiles(String dir, int modelArch)` signature, the constant for Medium Streaming (find it: `Models.java`/`JNI.java` - give its numeric value), whether `setUpdateInterval(double)` must be called before or after load, and what `loadFromFiles` does beyond loading (it creates a default stream - say exactly when).
2. Streams: `createStream()`, `startStream(int)`, `addAudioToStream(int, float[], int)`, `stopStream(int)`, `freeStream(int)` - exact semantics, what `startStream` resets, what `stopStream` flushes (does it emit a final?), what happens on `freeStream` without stop. Is there any threading requirement documented in the sources? (search comments for thread/synchronized).
3. Audio contract: float range, sample rate handling (resampling inside?), required chunk sizes or multiples (search comments for 80 ms / 1280 / frame_len), and what happens with very small chunks.
4. Events: `TranscriptEventListener` + `TranscriptEvent` visitor - list every callback, which ones fire for partials vs finals, the fields of `TranscriptLine` (id, text, isComplete, lastTranscriptionLatencyMs, startTime, duration), and the exact listener registration call (`addListener(Consumer<TranscriptEvent>)`?). Show the canonical dispatch boilerplate (`event.accept(new TranscriptEvent.Visitor() {...})`) with all methods you must implement.
5. Update interval: how `isUpdateDue` works (`pendingSeconds`/`lastPassSeconds`), the floor (>200 ms? search), and what `setUpdateInterval(0.2)` actually changes (file:line).
6. Failure modes visible to a test: what exceptions does load throw when a model file is missing/corrupt; what does a bad arch value do; does the library verify file names (search for streaming_config.json / tokenizer.bin / frontend.model.ort strings); anything about x86_64/ABI selection in the Java layer (`JNI.ensureLibraryLoaded`, System.loadLibrary paths).
7. A minimal complete Kotlin snippet (JUnit test body) that: loads from a model dir with arch constant, sets update interval 0.2, creates+starts one stream, feeds float chunks of 1280 samples, records every event with elapsedRealtime into a list, stops and frees, closes. Kotlin only; no project-specific imports.

## Constraints
- Cite file:line for every claim. If the sources are silent on a point, write UNKNOWN (sources silent) - do not guess.
- Do not invent APIs that are not in the attached sources.

## Deliverable
Write `RESULT-B.md` with the 7 sections above. Keep the snippet compile-clean (correct Java/Kotlin names from the sources).
