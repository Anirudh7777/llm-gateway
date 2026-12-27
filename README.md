# llm-gateway

[![CI](https://github.com/Anirudh7777/llm-gateway/actions/workflows/ci.yml/badge.svg)](https://github.com/Anirudh7777/llm-gateway/actions/workflows/ci.yml)
[![End-to-end](https://github.com/Anirudh7777/llm-gateway/actions/workflows/e2e.yml/badge.svg)](https://github.com/Anirudh7777/llm-gateway/actions/workflows/e2e.yml)

A Spring Boot gateway that sits in front of an LLM inference server and adds the things a model server should not do itself: API-key authentication, per-client rate limiting, request validation, usage tracking, metrics, and honest error handling.

It is built to front [mini-llm-inference-server](https://github.com/Anirudh7777/mini-llm-inference-server) (a from-scratch PyTorch server with a KV cache and continuous batching), but it speaks the same OpenAI-style `/v1/completions` shape, so any server with that API works behind it.

```
 client ──X-API-Key──▶  llm-gateway (Java 21, Spring Boot, WebFlux)  ──▶  inference server (Python)
                         │  1. authenticate the key
                         │  2. rate limit that client (token bucket)
                         │  3. validate the request
                         │  4. forward; relay JSON or stream events as they arrive
                         └─ 5. count requests and tokens, expose metrics
```

## Why this exists

A model server is good at one thing: running the model. Everything around it (who is calling, how often, what they are allowed to ask for, what happens when the model is slow or down) belongs in a separate layer. This is that layer, written the way I would write it for a Java backend.

## API

| Endpoint | What it does |
|---|---|
| `POST /v1/completions` | Forward a completion. Set `"stream": true` for server-sent events. |
| `GET /v1/usage` | The calling client's own totals: requests, errors, prompt and completion tokens. |
| `GET /actuator/health` | Health check. Open, no key needed. |
| `GET /actuator/prometheus` | Metrics, including `gateway_requests_total` and `gateway_tokens_total` per client. |

Every `/v1/**` call needs an `X-API-Key` header.

```bash
curl -s http://localhost:8080/v1/completions \
  -H "X-API-Key: demo-key-change-me" -H "Content-Type: application/json" \
  -d '{"prompt": "Once upon a time", "max_tokens": 20}'

# streaming: tokens arrive as the model produces them
curl -N http://localhost:8080/v1/completions \
  -H "X-API-Key: demo-key-change-me" -H "Content-Type: application/json" \
  -d '{"prompt": "Once upon a time", "max_tokens": 20, "stream": true}'
```

### Errors

Every failure has the same shape, so clients only parse one thing:

```json
{"error": {"code": "rate_limited", "message": "Rate limit of 30 requests per minute exceeded. Retry in 2s."}}
```

| Status | `code` | When |
|---|---|---|
| 400 | `invalid_request` | Empty prompt, `max_tokens` out of range, `temperature` outside 0 to 2, malformed JSON |
| 401 | `unauthorized` | Missing or unknown API key |
| 429 | `rate_limited` | Over the client's limit. `Retry-After` says how long to wait. |
| 502 | `upstream_error` | The model server returned a 5xx |
| 503 | `upstream_unavailable` | The model server could not be reached |
| 504 | `upstream_timeout` | The model server did not answer in time |

## Design decisions

- **WebFlux, not Spring MVC.** Streaming is the main reason. A blocking thread per open stream wastes a thread for the whole time a model is generating. With the reactive stack, an open stream costs almost nothing while it waits for the next token.
- **Token bucket rate limiting, per client.** A client can burst up to its limit, then settles to the steady rate. Unlike a fixed window there is no moment where the whole allowance resets at once. Responses carry `X-RateLimit-Limit` and `X-RateLimit-Remaining`.
- **Limits are enforced before the model sees the request.** A `max_tokens` over the configured cap is rejected at the gateway, so one client cannot hold a batching slot for a very long generation.
- **Keys are compared in constant time**, so response time does not leak how much of a key was right.
- **Failures are classified, not passed through.** A slow model is a 504, a dead one is a 503, a crashing one is a 502. The caller can tell them apart, and so can your dashboards.
- **Streaming failures arrive as an `error` event.** By the time a stream fails, the 200 status is already sent. The gateway ends the stream with a final `event: error` instead of silently cutting the connection.
- **Streaming idle timeout.** For streams, the timeout is the longest allowed silence between events, not a cap on the whole stream.

## Run it

Start the inference server (from the [mini-llm-inference-server](https://github.com/Anirudh7777/mini-llm-inference-server) repo):

```bash
python -m miniserve.server --model random-56m      # serves on :8000
```

Start the gateway (Java 21 and Maven):

```bash
mvn spring-boot:run                                 # serves on :8080
```

Configuration is in `src/main/resources/application.yml` and can be overridden with environment variables:

| Variable | Default | Meaning |
|---|---|---|
| `GATEWAY_UPSTREAM_URL` | `http://localhost:8000` | Where the model server is |
| `GATEWAY_REQUEST_TIMEOUT` | `60s` | Max wait for the model (idle gap for streams) |
| `GATEWAY_MAX_TOKENS_LIMIT` | `256` | Largest `max_tokens` a request may ask for |
| `GATEWAY_DEMO_KEY` | `demo-key-change-me` | The demo API key. **Change it.** |
| `GATEWAY_DEMO_RPM` | `30` | The demo key's requests per minute |

Add more clients by adding entries under `gateway.keys` in `application.yml`.

## Tests

```bash
mvn verify
```

- **Unit tests** for the rate limiter run on a fake clock, so they are instant and never flaky: burst, continuous refill, `Retry-After`, the capacity cap, and independent clients.
- **Integration tests** run the whole gateway against a fake upstream (MockWebServer) that plays the model server. They cover: auth, forwarding with defaults, JSON and streaming relay, token counting, validation, upstream 500 to 502, a slow upstream to 504, and the 429 path with its headers.

The tests need no model and no Python, so CI runs them on every push.

### End-to-end

A second workflow starts the **real** inference server (PyTorch, 56M-parameter random-weight model) and the gateway together on a GitHub runner, then sends real requests through both with [`scripts/e2e.sh`](scripts/e2e.sh). It checks that a missing key gets a 401, that a normal completion and a streamed one both work, and that the gateway's usage counts match. Open the latest run's summary to see the actual output.

The model has random weights, so the generated text is gibberish. That is expected: the point is the plumbing, not the prose. To run the same check yourself, start both servers as above and run `bash scripts/e2e.sh`.

## Limits

- Usage totals are in memory and reset on restart. Billing-grade accounting would need a database.
- API keys live in configuration. A real deployment would load them from a secret store and hash them.
- For streams, prompt tokens are not known (the upstream does not report them while streaming), so only completion tokens are counted.
- Actuator endpoints are open. Put them on an internal port or behind network rules in production.
