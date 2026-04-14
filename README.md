# CalendarMcp

Second reference MCP-providing app for [AAOSP](https://github.com/rufolangus/AAOSP).

Shipped in v0.5 to prove AAOSP works with multiple MCPs — and that the
on-device LLM can chain tools across apps naturally. Wraps the system
`CalendarProvider` so the LLM can list, find-free-time in, and create
events via tool calls.

## Tools

**Read tools** (no consent prompt):

- `list_events(range)` — upcoming events in a range (`today`,
  `tomorrow`, `week`)
- `find_free_time(duration_minutes)` — next free slot of the requested
  length, within the next 7 days

**Write tools** (declared with `android:mcpRequiresConfirmation="true"`,
so every call pops the launcher's 4-button HITL prompt):

- `create_event(title, start, end?, description?)` — create a new
  event; `start` accepts ISO-like (`2026-04-15 19:00`) or relative
  (`tomorrow 7pm`, `tonight 9pm`)

## Cross-MCP chaining demo

The canonical multi-MCP demo flows Contacts + Calendar:

> *"schedule dinner with Sarah Chen next Tuesday 7pm"*

1. LLM emits `<tool_call>search_contacts{query:"Sarah Chen"}`
   (iteration 0).
2. Launcher shows tool-call card for ContactsMcp.
3. `<tool_response>` returns the match. Model reasons about start
   time ("next Tuesday 7pm" → `2026-04-22 19:00`).
4. LLM emits `<tool_call>create_event{title:"Dinner with Sarah Chen",
   start:"2026-04-22 19:00", description:"..."}` (iteration 1).
5. CalendarMcp requires consent → launcher's `ConsentPromptCard`
   appears with the per-arg readout.
6. User taps *Once* → service tries to write. First time,
   `WRITE_CALENDAR` isn't held → service returns
   `{"error":"needs_permission"}` in ~5 ms; the launcher's
   *Open settings* card surfaces (v0.5.1: framework
   short-circuits the chain so this card stays as the final chat
   element). The PendingIntent-proxied grant flow — tap Allow and
   chain directly to the runtime grant without leaving the launcher
   — is the v0.6 item.
7. Event created, final assistant turn summarizes.

Both tool cards accumulate in the chat (v0.5 conversation-history
rendering), so the user sees the full chain play out.

## Runtime permission layering

`WRITE_CALENDAR` is declared as `uses-permission` but **not** added to
`default-permissions-aaosp.xml` — same decision as ContactsMcp's
`WRITE_CONTACTS`. This exposes the two-layer consent model end-to-end:

1. **HITL tool consent** (LLM → tool) — the launcher's
   `ConsentPromptCard` gates the call the model *wants* to make.
2. **Android runtime permission** (tool → ContentProvider) — the MCP
   service itself must hold `WRITE_CALENDAR` to touch
   `CalendarContract`.

`READ_CALENDAR` is treated as low-risk and can be default-granted via
`default-permissions-aaosp.xml` (opt-in by the app owner) so
`list_events` and `find_free_time` work on first boot without a
permission dance.

## Natural-language time parsing

`create_event`'s `start` / `end` arguments accept a handful of friendly
formats so the LLM doesn't need to produce rigid ISO-8601:

- `2026-04-15 19:00` / `2026-04-15T19:00`
- `tomorrow 7pm`, `tomorrow 19:30`
- `tonight 9pm`, `today 3:15pm`

If `end` is omitted, defaults to `start + 1 hour`.

## Calendar selection

Writes target the first calendar with
`CALENDAR_ACCESS_LEVEL >= CAL_ACCESS_CONTRIBUTOR`. On stock Cuttlefish
with no synced account, `CalendarProvider` still exposes a local
calendar for this purpose — works out of the box.

---

See the [AAOSP umbrella](https://github.com/rufolangus/AAOSP) for the
full project and [architecture](https://github.com/rufolangus/AAOSP/blob/main/docs/AAOSP_ARCHITECTURE.md)
for the technical detail.

## License

Apache 2.0.
