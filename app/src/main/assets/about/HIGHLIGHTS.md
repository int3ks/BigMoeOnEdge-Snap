December 2026
• 8.27: "Choose model" tests Google's models and lists only those your key can use, the quickest first.
• 8.26: Server models and big brother: "Choose model" lists the models the server offers, no more typing names.
• 8.25: Gemini and other cloud services also work as the model of a chat (server models). Big brother has rules for when to ask: only on request, for hard questions, or for every knowledge question.
• 8.24: Big brother has a list of its own with a Test button, shows live what happens, and gives up on a silent server after 30 seconds.
• 8.23: Big brother – the model may ask a larger one (your PC or a cloud service) when a question is too hard for it; if one has reached its limit, the next one is asked. Settings → Web search.
• 8.22: fixed – a chat could close the app every time it was opened (an answer that thinks and then calls a tool). Such chats open again.
• 8.22: a chat that crashed the app opens as plain text, so you can still read, export or continue it. A shared log starts with the last crash.
• 8.21: Auto cores – set how many cores stay at least when the device gets hot; the slowest go first again.
• 8.21: the performance log holds the stack trace of a crash.
• 8.20: the model folder you used last is on top of the Models page, and the chat's model menu follows right after a load.
• 8.19: the performance log records the cores really used and ranks every engine version on its own.
• 8.19: new format guide on the download page – which quant for quality, speed and the NPU.
• 8.18: new engine – llama.cpp of 19 December and the new Hexagon 2.0 NPU backend. If something does not work, go back to 8.17, the thoroughly tested version (GitHub → Releases → 8.17 says how).
• 8.18: more free RAM with NPU prefill, with new chats at a large context and while loading big models.
• 8.18: the NPU also reads IQ4_XS, IQ2_XXS, Q5_0 and Q5_1 files.
• 8.18: new models – MiniCPM5 MoE, Hy4 Flash, Inkling 2 Mini, Mistral NemoChonk.
• Chat: finished tool calls under an answer (e.g. read_webpage) hide behind its stats; tap the stats to see them.
• Chat: sending closes the on-screen keyboard so you can read more; tap the input to open it again.
• Chat: the answer footer shows only one line; tap the stats to see all stats, the answer pager and run details. The links button sits inside the answer.
• New colour scheme "Claude New" (dark, like the redesigned Claude app).
• Chat: the folded work line shows seconds while reading and t/s while thinking, with words that fit the step (reading, pondering, researching, working).
• Chat: a turn's work (thinking, tool calls, results) is one foldable block like in Claude — one moving cue while it works, a summary afterwards; opened it lists the steps, each step opens on its own.
• Status texts (tool calls, timings, "Thought for …") follow the app language.
• Server models: Wake-on-LAN — MAC address, optional external address (e.g. your DynDNS name + port); the PC is woken when it does not answer.
• Fix: two "---" lines in an answer no longer turn the text between them into a "Prompt" box.
• Chat: the thinking button is a menu — thinking off/on or the model's effort levels (low, high, xhigh …) and a decoding preset per chat.
• Downloads ask which (sub)folder of the model folder to save into, or create a new one.
• Downloads: filter by type (model, mmproj, MTP, engram, LoRA).
• Model folder subfolders get their own foldable card; attach lists show only files of the same folder.
• Engram tables: split a Qwen4 model's n-gram table off into its own file and attach any table file of the same model (e.g. one Q8_0 table for all quants).
• Model card: Check / Remove MTP head writes a copy without the MTP head (-noMTP.gguf); MTP without head and drafter now simply loads without MTP.
• NPU memory error at load: no second load by itself any more, "Restart app" button (also in the chat); the model card shows whether a model has its own MTP head, the loaded model whether MTP is really active.
• Qwen4 (Qwen4-35B-A3B) runs: new architecture ported into the engine, its large n-gram table read from flash, MTP head, decoding presets "Qwen4" and "MTP".
• Model card reworked: Load / Unload, copy and delete in the header; options on tiles side by side on a tablet; context size per model; the card's own settings listed under its name.
• Tool calls in the Qwen-Coder form are understood; a chat without tools no longer runs a tool call the model writes anyway.
• Notification while a model is loaded (memory, Unload) and a Stop button in the answer notification.
• Hugging Face page: pause / resume, parallel downloads, several quants, parameter range, token for gated models (synced via OneDrive), alternating rows.
• Auto cores: the accepted throttle step is selectable.
• Settings no longer lock each other; conflicts are resolved at load, with notes. Tooltips on the controls.
• About page with version history and licenses.
• Archive also for MTP drafters, LoRAs and vision projectors; Eject for USB source folders.
• The vision projector is only in memory while an image is read (fixes low-memory kills on 12 GB phones).
• Continue button for a run stopped before its answer: goes on with what it found, instead of starting over.
• Termux: files a command makes show up in Chat files; one button installs Python and the usual agent tools.
• Tools on request: leave tools off for a short prompt; the AI asks for them (e.g. Termux for a PDF) when it needs them.
• Synthwave colour palette (as in HeadSpark and SamTweak).
• Livelier status while the model works: changing words ("Pondering…", "Connecting the dots…"); speed, tokens, command output and the reasoning text folded away (tap to show); animated 3D dots (orbit, tetrahedron, cube, helix, atom …) instead of the blinking dot.

November 2026 (7.x)
• Version numbering 7.NN.
• Agent: ask-user tool, web budget per message, automatic compaction of long chats, actions folded into one line, wiki and help tools.
• Engine: persistent compute threads, one core per thread, Auto cores by Android's throttling signals; fixes and speed-ups ported from upstream BigMoeOnEdge 0.41–0.46.
• Expert cache Auto grows with free RAM; droppable cache share; sliding-window layers keep only their window.
• OneDrive chat sync, chats as files; server models over the OpenAI API.
• Hugging Face search on its own page with a format guide.
• App language from JSON files, translation mode.
• Performance log with export for Claude, crash counting, settings advice per model.

October – November 2026 (0.6.x, fork start)
• Fork of BigMoeOnEdge+ 0.6.0: NPU prefill on the Hexagon, MTP fix.
• Model archive on external storage, KV snapshots on disk, memory estimate per model, cancel a load.
• Agent with Termux, dictation and read aloud offline, share into the app, decoding presets, regenerate keeps earlier answers.

The full list of changes is CHANGELOG.md on GitHub.
