---
paths:
  - "dashboard/**"
---

# Dashboard conventions

Examples are excerpts from `dashboard/src`; the named files under `dashboard/src` are the reference to copy from.

- **Generated API types are never hand-edited.** `dashboard/src/api/schema.ts` comes from
  `control-plane/openapi.json` through `npm run gen:api`. A contract change regenerates it in the
  same PR as the control plane change.
- **All request/response HTTP goes through `dashboard/src/api/client.ts`**; the event stream is opened
  only in `dashboard/src/state/RunsProvider.tsx`. Components and pages never call `fetch` or `EventSource`.
- **Branch on the Problem Details `type`, never on `detail`.** `type` is the stable
  `urn:agent-runner:problem:<slug>`; `dashboard/src/api/errors.ts` declares the type constants (checked with `satisfies`), and each component maps them to its own text (`toFailure` in `ApprovalPanel.tsx`).
- **Untrusted text is rendered as React text.** Run output, model reasons and reviewer text come
  from users or the model. Never use `dangerouslySetInnerHTML`.
- **Notice ownership.** A user-facing outcome notice for a request (such as "Already decided" after
  a `409`) is owned by the page that holds the entity, keyed by the entity id, so it survives the
  sender unmounting. The child component calls the page's setter and the provider's reloads unconditionally, and gates
  only its own local state updates on being mounted (`ApprovalPanel.tsx`, with its page
  `RunDetailPage.tsx`, both under `dashboard/src`).
- **The `/api` proxy** keeps `changeOrigin: false`, forwards `Origin` unchanged, and never sets
  `server.allowedHosts` or `preview.allowedHosts` to `true`. Each of these is what keeps a foreign
  page from using the proxy's client key, through DNS rebinding or a rewritten Host. Every server
  that adds the client key (the Vite proxy, the dashboard image's nginx) answers only `localhost`
  and `127.0.0.1` as Host and refuses any other Host before the key is added: Vite through its
  default `allowedHosts`, nginx through a `default_server` that returns 421. A spec that forwards
  `Host` names this check and a test that sends a rebinding Host.
