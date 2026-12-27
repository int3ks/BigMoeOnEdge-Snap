# Product decisions (Tom, Oct–Dec 2026)

Condensed from Claude's chat memory on 2026-12-12. Read on demand. What was built is in CHANGELOG.md; open work in
OPEN_IDEAS.md. These are the standing rules behind it.

## Models and storage
- No models in app-private storage. `/Models` holds tested, good models; external storage (several local sources:
  USB sticks, SSDs) is only an archive. Per model: copy to `/Models` or use in place. Network sources are deferred.
- Auto cores gives up the slowest cores first when the device throttles (Tom, 2026-12-25; the other order was tried in
  8.19 and was slower). The fewest cores that stay are a setting.
- A chat must never lock the user out: one that crashed the app opens as plain text next time.
- Model lists are ordered by last use, everywhere. The folder of the last used model is on top of the Models page, above
  other folders and loose models.
- One subfolder per model family (GGUF, MTP, vision, Engram, LoRA together); attachments are offered only from the
  same folder. Downloads ask for the target folder; filter by file type.
- Loading can be cancelled. Memory estimates only warn, never block (he wants to experiment).
- Do not fix quirks of a single model in the app; investigate first.
- NPU memory errors: no automatic fallback load attempts; "Restart app" restarts without loading a model.

## RAM and cache
- Prefer a smaller expert cache that stays in RAM over a large one swapped to zram. Show free RAM and BigMoe's zram
  share in the chat. Auto cache grows from the configured value and never shrinks below it.
- Decode runs on cores 0–5 on the tablet (prime cores add heat): do not keep proposing the prime cores.

## Chats, settings, sync
- Chat JSON files are the source of truth, the DB is only an index; file name = chat title (counter on clashes).
- OneDrive sync with BigMoe's own app registration and folder; newer version wins; no encryption. API keys may sync
  via OneDrive but must never reach git.
- A chat deleted elsewhere is not deleted locally in silence: show "deleted on OneDrive". Deleting a chat asks first
  and lists the affected files; never delete outside the BigMoe folder unless explicitly allowed.
- Switches in Settings are defaults for new chats; a chat's own switches travel with the chat.
- Thinking level and decoding preset are chosen in the chat; decoding parameters never change automatically with
  the thinking level.
- Regenerate variants are stored with the chat and show the model used and its stats.

## Voice, server, agent
- Dictation only fills the input field (no auto-send); read-aloud per button; Google online recognition is allowed.
  A conversation mode (speak → read aloud → mic on) may come later.
- Server models via OpenAI-compatible API, with built-in wake-on-LAN, so one model needs only one entry.
- Big brother (a larger model over the API) is a sub-function of web search, no button of its own; the local model decides
  when to ask and what the larger one needs; the user is asked first, as for the web.
  It must be fast: one sentence out, the shortest useful answer back; never let either grow.
  Its servers are entered in its own settings; the Models page's are never offered there, and no PC is woken for a question.
  Only models on the device get the tool, never a server model.
- Agent: be sparing with web search/page fetches; tool actions take one collapsible line in the chat.

## Housekeeping
- Translations: users translate the JSON with another AI; entries identical in all languages stay in the file.
- The project keeps growing: propose removing obsolete code.
