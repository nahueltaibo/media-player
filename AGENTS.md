# Agent notes

## CI runs on homelab-p1

GitHub-hosted minutes on private repos cost money, so CI runs on our own runner on homelab-p1.

- The repo opts in with the Actions variable `CI_RUNNER=homelab-ci`, which is already set.
- Every job uses `runs-on: ${{ vars.CI_RUNNER || 'ubuntu-latest' }}`. Keep it that way in any new workflow or job.
- The runner image has git, curl, jq, python3, unzip and Docker, but no Java, Android SDK or `gh`. Install tools with setup actions, as [ci.yml](.github/workflows/ci.yml) does.
- If homelab-p1 is down and jobs queue, delete the variable to fall back to GitHub-hosted runners: `gh variable delete CI_RUNNER`.
- Remove the variable before making the repo public.

Runner setup and risks: [homelab bootstrap §13](https://github.com/nahueltaibo/homelab/blob/main/docs/bootstrap.md#13-ci-runners-for-private-repos).
