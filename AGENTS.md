# Slopify

Slopify is a self-hosted music streaming project. Prioritize security, performance, clean code, and simplicity.

## Repository layout

- `server/` contains the Rust backend.
- `client/` contains the Kotlin Multiplatform mobile and desktop applications. Android and Linux desktop are the primary targets. Other platforms are secondary.
- Keep server and client builds and releases independent. Changes that span the API and its client can land together in one pull request.

## Working on the project

- Leave legal assessments to the maintainer. Do not review terms of service, licensing, or other legal matters or use them as implementation criteria unless the maintainer explicitly requests a legal review.
- Keep Slopify independent of any music provider. Use stable Slopify IDs for catalog entries and playlist references. Map external IDs separately and allow metadata and audio to come from different providers.
- Get the maintainer's approval before adding a dependency or choosing or changing any part of the technology stack. When proposing a choice, explain the need and the relevant trade-offs in security, performance, maintainability, and complexity.
- Use the simplest implementation that meets the task requirements. Reuse existing code and approved dependencies where they fit.
- Specify versions in Docker Compose files and files under `.github/`. Use the least specific supported version reference. Prefer `7`, then `7.0`, then `7.0.2` if needed.
- Verify changes with the relevant checks for each affected component. For client changes, check Android and Linux desktop when the behavior is shared or the change affects both targets.
- A task is complete only when all project components build successfully and their compilers and linters report no warnings or errors.
- Update README.md whenever a task is completed or new plans are made. Keep the roadmap and relevant usage instructions current.
- After completing and verifying each meaningful change, commit it automatically without waiting for a separate request. Follow Conventional Commits (e.g. `feat(client): add playlist controls`) and include only changes related to that commit.
