# Tools, personalities and extending Otto

What the model is allowed to do, who it is while doing it, and how to give it something new.
A personality is one YAML file, every integration shows up as a tool with its own confirmation
rule, and adding a tool means dropping one module into `otto/tools/`. See
[MCP.md](MCP.md) for the Google MCP host, [ARCHITECTURE.md](ARCHITECTURE.md) for entity memory and
subagents, and [SETUP.md](SETUP.md) for connecting accounts.

## Personalities

A personality is one YAML file — the whole "who" of the assistant:

```yaml
# config/personalities/otto.yaml
id: otto
name: Otto
voice:
  voice: Aiden                 # preset from the local Qwen3-TTS CustomVoice model
  instruct: Warm and friendly American male voice, relaxed pace, smiling tone.
llm:
  model: deepseek-4.1-flash    # any Lunaroute model can be picked in the UI
  temperature: 0.7
speech:
  fillers: ["One sec.", "Let me check."]
  tool_filler: "Let me check that for you."
system_prompt: |
  You are Otto ...
```

Edit it in the UI (settings → personality → *edit*) and it is saved to
`data/personalities/<id>.yaml`, shadowing the built-in file. Ship a new persona by dropping
another YAML into `config/personalities/` — it shows up in the UI on restart. Two are included:
`otto` (warm, dry, quick) and `sable` (calm and minimal).

`config/app.yaml → session.global_rules` is appended to *every* persona: the "you are being read
aloud, never use markdown" rules live there, not in each personality.

## Tools

Included out of the box (`otto/tools/`):

| Tool | Confirmation |
|---|---|
| `gmail_search`, `gmail_read`, `gmail_thread`, `gmail_labels`, `gmail_list_drafts` | – (MCP) |
| `gmail_draft` | – (MCP) |
| `gmail_label`, `gmail_unlabel` | – (MCP) |
| `gmail_send` | ✅ spoken + card — **opt-in**: only callable if you add `gmail.send` to `google.scopes` in `config/app.yaml` and reconnect (Google's MCP server has no send tool) |
| `calendar_list_events`, `calendar_search_events`, `calendar_get_event`, `calendar_list_calendars`, `calendar_suggest_time` | – (MCP) |
| `calendar_create_event`, `calendar_update_event`, `calendar_delete_event`, `calendar_respond_to_event` | ✅ (delete is marked dangerous) |
| `slack_list_channels`, `slack_read_channel`, `slack_search` | – |
| `slack_send_message` | ✅ |
| `people_search`, `people_profile` | – (People API: contact lookup and "who am I" for email sign-offs) |
| `get_current_time`, `remember`, `recall` | – |
| `start_background_task`, `list_tasks` | – (detached work) |
| `delegate_task` | – (only when *Parallel subagents* is on) |

Unconfigured integrations are hidden from the model automatically (no phantom tool calls), and
the UI shows them as "not connected" in the tool list. `gmail_send` is the one tool that starts
hidden even with Google connected: the default scope list deliberately omits `gmail.send`, so Otto
drafts and you press send.

### Adding a tool

Create `otto/tools/my_thing.py`:

```python
from .base import Tool, ToolContext, ToolResult

async def handler(ctx: ToolContext, args: dict) -> ToolResult:
    return ToolResult(
        ok=True,
        summary="what the model should be told",      # short, factual
        display={"kind": "text", "text": "shown in the UI card"},
    )

TOOLS = [
    Tool(
        name="my_thing",
        description="One sentence the model uses to decide when to call it.",
        parameters={"type": "object", "properties": {"q": {"type": "string"}}, "required": ["q"]},
        handler=handler,
        category="custom",
        # requires_confirmation=True,           # or a predicate: lambda args: args["dry_run"] is False
        # confirmation_prompt=lambda args: "…?", preview=lambda args: {...},
        # timeout_s=30, available=lambda: bool(os.environ.get("MY_KEY")),
    )
]
```

Restart the server. That is the entire extension mechanism — no registration call, no config.
Out-of-tree tools also work: point `OTTO_TOOL_PLUGINS=/path/to/tool.py,/path/to/other.py` at files
that expose the same `TOOLS` list.

**Related:** [MCP.md](MCP.md) — the Google MCP host and the tool-name policy layer ·
[ARCHITECTURE.md](ARCHITECTURE.md) — entity memory, background jobs and parallel subagents ·
[SETUP.md](SETUP.md) — connecting Gmail, Calendar and Slack for an account.
