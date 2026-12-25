# Open ideas / not done

Moved out of CLAUDE.md to save tokens (state 2026-11-11).

* GitHub Actions use Node-20 based `@v4` actions (warning only): bump checkout/cache/upload/download-artifact/
  setup-java/gradle actions to newer majors with a test run.
* MTP drafters in the model folder are recognised by name only (`mtp-…`, `-mtp-`, `_mtp_`, `-shared-mtp`);
  size-based detection was suggested.
* Notion wiki (DE + EN pages "BigMoeOnEdge²") is not updated with the features since ~v0.6.30.
* Upstream watch: `docs/UPSTREAM_WATCH.md` (reviewed up to 0.59.0 on 2026-12-25).
* Unit tests: the APK workflow only assembles. `.github/workflows/unit-tests.yml` runs `testDebugUnitTest` on demand
  (REST dispatch, like release.yml). State 2026-12-07: 481 tests, 28 fail (PaletteTest, RunShellTool probe and toolsDisabled updated to current behaviour). State 2026-11-08: 455 tests, 31 fail, all of them already failing before the
  Plus 0.6.5 port (every AgentControllerTest: IllegalArgumentException in `env()` → `loadModel`; plus DeviceTunerTest,
  LoadConfigTest defaults/index/csv, Artifact*, ToolProtocol smart quotes, WebSearch empty query, PaletteTest).
  Tests needing an HTTP server use `testutil/HttpServer.kt` (the JDK's com.sun server is not on the Android classpath).
* Not ported yet from upstream: `image-max-tokens` (Snap scales pictures to Settings → image size instead), the
  checkpoint after an image (Snap clears the KV around image turns).

* Settings: remove stale DataStore keys left by v0.6.71-0.6.73 (`prefill_gpu`, `dense_prefill`, `dense_decode`) so they no longer show up in the settings export (drop them on start or skip unknown keys when exporting).
* **8.18 on the device (performance logs of 2026-12-25).** MagicPad, Qwen4 Q4_0, 505-token prompt: decode as on 8.17 (compute
  96 ms/token on both), NPU prefill no faster (10.7 s against 8.7 s, more flash wait), load 17.5 s instead of 29–32 s (one
  load). One NPU pass takes 8–13 s for 440 to 850 tokens: it reads 10–13 GiB of experts, so flash and upload decide, not the
  NPU's arithmetic. Still to measure: batch width 2048 on long prompts, UD-IQ4_XS on both devices, Mix-33G on the MagicPad.
* **S25 Ultra, 8.18:** Q4_0 5.7–6.7 t/s; Mix-33G 4.6 t/s with half the expert cache (1.7 GB against 3.0–3.6 GB): RAM decides, the
  vec_dot kernels of Q4_0, IQ4_NL, IQ4_XS, Q4_K and Q5_K cost the same per weight (llvm-mca, Cortex-X4 model; IQ3_S 2.6x).
* **Open: Java crash on the S25 Ultra, 8.18, 2026-12-25 20:04:15**, 0.1 s after a Q4_0 answer was saved. Two possible causes
  are fixed in 8.22 (service stopped while its next start was queued, unguarded writes after the answer); the trace itself
  was never seen. It should be at the start of `<workspace>/.bigmoe/logs/bigmoe-20261225-223919.log` on the phone.
* **Auto cores on the S25 Ultra** (8.19 log of 2026-12-25, IQ4_XS): 5 cores 6.0-6.2 t/s for up to 55 s at status 2-3, 2 cores
  3.7-4.2 t/s. Open: how long 5 cores hold that speed, and cores 0-4 (no prime cores) with Auto off.
* **Auto cores adds too many cores** (8.20/8.21 log, S25 Ultra, step 3): 5 cores 6.3 t/s, 6 cores 6.7, 7 cores 5.6 over 435
  tokens, 8 cores 3.4. An added core stays at 95 % of the speed before (KEEP_RATIO), so useless ones pile up and the next
  answer starts with them. Proposed: keep only what is at least 3 % faster, never use all cores, a "most cores" setting.
* CPU prefill of 50 tokens took 8 s on the S25 Ultra, a whole NPU pass 6-9 s: 64 tokens is a good threshold there, 128 too high.
* An answer during which the app went to the background: Android took over 2 GB from it, 3.4 t/s. Leave such answers out
  (maxSwapMb and majflt_per_token are high).
* KV snapshots: confirm on the device with MTP (draft context file) and with the NPU prefill (KV in the Hexagon host
  buffer); no setting for the 6 GB budget yet; a deleted chat's snapshot goes only when the budget pushes it out.
* Model archive: the first fetch on the device (v0.6.80) was far too slow, cause open (drive, USB link, FUSE layer or
  the copy loop: 8 MiB blocks, RandomAccessFile -> FileOutputStream). The progress line shows MB/s since then; compare
  fetch into app storage vs model folder vs "Use in place" before changing the copy code. Attachments (drafter, mmproj)
  are separate archive entries and are fetched one by one.
* Archive network sources (not started, Tom decides later): SMB direct (Java SMB library, check it on MagicOS first),
  HTTP directory listing (`python -m http.server` on the PC), or SAF via a provider app. Fetch and move only - no
  "Use in place" without a file path.
* Q4_0 experts are not repacked (session.cpp loads with "no repack"), so Q4_0 decodes slower than Q4_1 on the CPU
  (perf log 2026-11-21: compute 0.28–0.30 vs ~0.19 s/token, 35B-A3B, 6 threads). Repacking an expert into the
  interleaved Q4_0 layout when it enters the cache would give Q4_0 the i8mm kernels; Q4_0 is already the NPU's native
  format (least RAM and flash per prefill). Measure: compute_s_per_token Q4_0 vs Q4_1, same cores and prompt.
* Decode cost grows with context: G4-MeroMero compute 0.165 → 0.31 s/token at ctx 0.8k → 7.3k (partly hot device).
  Check the CPU flash-attention path with Q8_0 KV against F16 KV.
* NPU prefill is still one full expert sweep per piece; a prompt longer than batchWidth costs a sweep per batch. A
  wider device graph or a layer-major device prefill would read the experts once per prompt.

## Qwen4 notes kept from the upstream check (2026-12-05)

Hexagon 2.0 (#32582), #32519 and the other candidates of that list came with the llama.cpp move of 8.18.

* **Row stream never serves qwen4exp's n-gram table** (perf log 2026-12-05): the 11 GB table is held back
  (oversized or keep_mapped) before the row policy runs, so the Row-stream window only covers token_embd (333 MiB).
  The table is read through the mapping, with llama_prefetch_rows (MADV_WILLNEED) issuing each token's rows ahead.
  On the S25 flash waits were ~14 % of a decode token: parallel row-stream lanes are not worth it for Qwen4.
* No upstream change found that would double decode speed on the tablet's CPU.

## Seen in upstream 0.46–0.59, not taken (2026-12-25)

* **Decoding on the NPU with a device expert cache** (#907): reports say 5.5–8.4 t/s on a 12 GB phone, the fix after them is
  not confirmed on a device. The tablet's CPU does 9–10. Look again when upstream has numbers.
* **Cache fitted to the free memory at open** (#835): against our rule that Auto never goes below the configured size.
* **Speculation under a sampling chain** (#810), reasoning budget (#823), LoRA/projector pairing (#897), planner: not needed or
  already solved differently here.
* llama.cpp after 76559a2: NEON fused multiply-add in the i8mm Q4_K path (#33543, 1–2 % prompt) comes with the
  next move (Helldez already has `bmoe/rc-0.60.0-bump`); the NPU's gated DeltaNet fix (#34902) is in, see `patches/0011`.
