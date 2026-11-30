# storekeeper-api: rules for Claude

- No secrets: never put passwords, tokens or keys in committed files. Do not read `.env` or `.env.local` files.
- Never push and never add a remote. Never remove git worktrees with `--force`.
- Do not commit `docs/handoff/` or `agent-handoff/`.
- One commit per item of a prompt. Run only the tests you add or touch.
- Report in a few lines per item.
- Use the Edit tool for changes to existing files, not shell string replacement.
- Do not upgrade or change a dependency version unless asked. No snapshots, milestones or Quarkus 4.x.
- Build with JDK 21 (`JAVA_HOME` pointing at a JDK 21) and the Maven wrapper.

Money is integer pesewas. `shop_id` comes from the JWT, never the request body. Events are immutable. Contract fixtures live in `contract/` and are shared with the PWA.
