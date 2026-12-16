---
paths:
  - "deploy/**"
---

# Deploy conventions

- Python under `deploy/` uses the standard library only, is typed, and passes `ruff check` and `ruff
  format --check` with `--config worker/pyproject.toml`. Its pytest tests sit beside it and run in
  the worker job (`pytest -q ../deploy/<dir>`). A script that must refuse an old Python keeps its
  source parseable by the Python 3.9 grammar.
