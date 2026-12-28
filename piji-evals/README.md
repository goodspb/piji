# piji-evals

Runs real tasks with real models to see whether a change to the harness helps. An experiment runs every task with a
control and a treatment that differ in one thing, and compares pass rates, tokens, turns and cost. Not part of
`./gradlew check`: every run costs tokens.

> **Commands run on your machine.** Each run gets a temporary copy of its project, an empty home directory and no API
> keys in its shell, but that is not a sandbox: the model's commands can reach anything you can. Run evals in a
> container or a virtual machine if that worries you.

```sh
./gradlew :piji-evals:run --args="--list"
./gradlew :piji-evals:run --args="smoke --model anthropic/claude-sonnet-5-5 --runs 3"
```

Keys come from `~/.piji/auth.json` or the environment, and custom models from `~/.piji/models.json`, as in the CLI.
Nothing else in `~/.piji` is read. Give `--model` more than once to run several models.

The results are in `.eval/<time>_<experiment>/`:

| File | Content |
|---|---|
| `protocol.json` | what was run: cases, variants, models, version and commit |
| `expected-runs.json` | every planned run |
| `observations.jsonl` | one line per finished run: score or error, tokens, cost, turns, tool calls |
| `sessions/` | the full transcripts |
| `report.txt`, `report.json` | the comparison |

A run that times out or whose request fails is errored, not failed. While any run is errored or missing, the pass rate
is withheld and the command exits with 1. Failed tasks alone do not change the exit code.

## Experiments

| Name | Question |
|---|---|
| `smoke` | Does the whole chain work? Easy tasks, compares nothing |
| `edit-shape` | Is `edit` with a list of replacements, as in piji, better than one replacement per call? |

## Adding an experiment

Put the tasks' projects in `cases/`, write the cases and variants in a class in the `experiments` package, and add
it to `Experiments.all`. Graders must be deterministic: they check files and exit codes, and never ask a model.
