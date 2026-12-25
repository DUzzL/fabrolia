# Contributing to Fabrolia

Thanks for helping. Fabrolia changes how a server ticks, so a small mistake can crash worlds or duplicate items.
These rules keep that from happening. [AGENTS.md](AGENTS.md) explains the code; read its sections 1 to 3 before you
change anything.

## Before you start

- **Look at the open pull requests and issues first.** Someone may already be working on the same thing.
- **Ask before large work.** Open an issue for a new feature, a rewrite or a speed-up that touches many files.
- **Behave exactly like vanilla.** Players, redstone, farms and datapacks must give vanilla's result. A change that is
  faster but different is a bug.

## Pull requests

- **Keep them small.** One fix or one idea per pull request. Small ones are reviewed first; large ones may be sent
  back to be split.
- **Do not mix** bug fixes, speed-ups, refactoring and formatting.
- Start from the current `main` and rebase instead of merging `main` into your branch.
- Say what was wrong, how you fixed it and how you tested it. Name anything you are unsure about.
- Do not change the version number. That happens at the release.
- `main` is protected. A change lands only when the build and the author check are green.
- Fixes must work without setup: on by default, no new option that a server owner has to know.

## Testing is required

Test every change thoroughly before you open the pull request, and write down in it what you ran.

1. **Unit tests and both builds pass:** `./gradlew :common:test :fabric:build :neoforge:build`
2. **A new test for every bug you fix.** It fails without your change and passes with it.
3. **A run on a real server.** Play or script the situation you changed, on Fabric and on NeoForge if both are
   affected.
4. **A comparison with vanilla** for anything that changes how the game behaves. The live cases in `tools/stability`
   do this.
5. **Numbers for speed-ups.** Same world, old and new jar, several runs each, with Lithium installed. Add a run
   without the special case you optimised, to show that it did not get slower.

A race that shows up once in many runs needs many runs, not one. If you could not test something, say so. An untested
pull request is not merged.

## Code

- Solve it in as few lines as the problem needs. No unused code, no helper with one caller, no option for a case that
  does not exist.
- Comments are in English and short. They say why, not what, and carry no history.
- Never swallow an exception or retry to hide a race. Fix the cause.
- Do not rebuild what Lithium already does.
- Commit messages start with a verb in the imperative (`Fix …`, `Add …`). The body explains why.

## AI tools

You may use AI tools. You are the author and answer for every line.

- **No AI as author, co-author or committer.** No `Co-authored-by` line for an AI tool, no "Generated with …" note
  and no session link in commits or pull requests. Turn this off in your tool. A check on every pull request
  looks for this; commits that have one must be rewritten before the merge.
- Read and understand the code before you submit it, and be able to explain it in the review.
- Cut what the tool wrote too long: comments that retell the code, checks for impossible cases, unused helpers.
- Run the tests yourself. A tool's claim that something works is not a test.

## Reporting bugs

Use the [issue tracker](https://github.com/DUzzL/fabrolia/issues). Add the Fabrolia version, the loader, the mod list,
the full `latest.log` or crash report and the steps that lead to the bug. Check whether it also happens without
Fabrolia.

## License

Fabrolia is licensed under the [GPL-3.0](LICENSE). By contributing you agree that your work is published under it. Only
submit code that you may license this way, and name the source of anything you took from another project.
