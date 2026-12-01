# Assistant (Hermes or any OpenAI-compatible endpoint)

The assistant button in the top bar opens a side panel where you can talk to your own agent from the couch: speak (on TVs with a speech recognizer, such as Google TV with the Google app), type with the on-screen keyboard, or press one of your suggestions. Home Assistant can open it too, with a question already asked.

![Assistant panel](images/assistant.jpg)

The launcher has no assistant of its own and no built-in provider. It sends the conversation to the endpoint you configure and shows the answer. It was built for [Hermes Agent](https://github.com/NousResearch/hermes-agent), so whatever your Hermes can do (Home Assistant tools, web search, memory, skills) works from the TV, but any server that speaks the OpenAI Chat Completions API works.

## Connect a Hermes agent

1. On the Hermes host, turn on its API server in `~/.hermes/.env`:

   ```sh
   API_SERVER_ENABLED=true
   API_SERVER_KEY=<a long random string>
   ```

   and restart `hermes gateway`. It listens on `127.0.0.1:8642`. The TV is on your LAN, so make it reachable there: run Hermes's API server on a LAN interface, or put a reverse proxy in front of it. Keep it off the internet.

2. In `config/common.json`:

   ```json
   "assistant": {
     "name": "Hermes",
     "url": "http://hermes.local:8642/v1",
     "model": "hermes-agent",
     "suggestions": ["What's on my calendar tomorrow?", "Turn on movie mode"]
   }
   ```

3. In `config/secrets.json`: `"assistant": {"apiKey": "<API_SERVER_KEY>"}`.

4. `python3 scripts/deploy.py --config-only`.

Test the endpoint from your computer first:

```sh
curl http://hermes.local:8642/v1/chat/completions -H "Authorization: Bearer $KEY" \
  -H "Content-Type: application/json" \
  -d '{"model": "hermes-agent", "messages": [{"role": "user", "content": "Hello"}]}'
```

## Options

| Key | Default | |
| --- | --- | --- |
| `name` | `Assistant` | Shown on the button and the panel. |
| `url` | (required) | Base URL including the version path, e.g. `http://hermes.local:8642/v1`. The TV posts to `<url>/chat/completions`. |
| `apiKey` | none | Sent as `Authorization: Bearer <apiKey>`. Put it in `secrets.json`. |
| `model` | `hermes-agent` | The `model` field. Use your provider's model name for other endpoints. |
| `systemPrompt` | none | Prepended as a system message. Hermes has its own persona, so leave it empty there; useful for plain LLM endpoints ("You are on a TV; answer in two sentences"). |
| `headers` | `{}` | Extra request headers, sent as given. For example Hermes's session headers (`X-Hermes-Session-Id`, see its [API server docs](https://github.com/NousResearch/hermes-agent/blob/main/website/docs/user-guide/features/api-server.md)) if you want the TV's chats to continue one Hermes session. Without them each panel is a fresh conversation. |
| `suggestions` | `[]` | Quick prompts shown before the first message. |
| `avatar` | none | Image for the panel header: an http(s) URL or `asset://...`. Without one, the first letter of `name` is shown. |
| `timeoutSeconds` | `120` | Agents that use tools can take a while; the panel shows "Thinking…" meanwhile. |
| `enabled` | `true` | `false` hides the button without deleting the block. |

## From Home Assistant

```yaml
action: event
event_type: tv_launcher_command
event_data: {room: living_room, command: assistant, prompt: "Summarise today's calendar"}
```

or `script.tv_launcher_ask_assistant` from the example package. A remote button can open it too: `"keyRemaps": {"PROG_BLUE": {"type": "builtin", "name": "assistant"}}`.

## Privacy

The conversation is kept in memory only while the panel is open and is sent to your endpoint and nowhere else. Speech recognition uses the TV's own recognizer (on Google TV that is Google's service). The API key is stored in the config file on the TV.

## Other endpoints

Anything OpenAI-compatible works the same way: a local model server (Ollama's `/v1`, llama.cpp server, LM Studio, vLLM), Open WebUI, or a hosted API. Requests are plain `POST <url>/chat/completions` with `{"model", "messages", "stream": false}`; the reply text is read from `choices[0].message.content`.
