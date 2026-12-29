# Slopify

Slopify is a self-hosted music streaming project. Prioritize security, performance, clean code, and simplicity.

## Repository layout

- `server/` contains the Rust API and the Python downloader in `server/downloader/`.
- `client/` contains the Kotlin Multiplatform mobile and desktop applications. Android and Linux desktop are the primary targets. Other platforms are secondary.
- Keep server and client builds and releases independent. Changes that span the API and its client can land together in one pull request.

## Architecture and code quality

- Before editing, trace the affected behavior from its entry point to its side effects. Find the existing implementation and tests. Extend the code that owns the behavior and keep unrelated cleanup out of the diff.
- Keep business rules testable with plain values. Parse HTTP, JSON, protobuf and database rows at the boundaries. Queue ordering, rating transitions and recording matching must run without Compose, Ktor, Axum, SQLx, gRPC or filesystem access.
- Let Compose render state and dispatch user actions. Let HTTP and gRPC handlers validate requests and translate responses. Put multi-step operations, retry decisions and transaction boundaries in one named function or use case per operation.
- Prefer a function for one operation. Introduce an interface when callers need interchangeable implementations or several operations share a lifecycle. Avoid pass-through layers, duplicate models and generic base repositories. Keep visibility as narrow as callers allow.
- Give each background job, stream, decoder and temporary file one owner. Clean up on success, failure and cancellation. Propagate coroutine cancellation. After asynchronous work, check that the session or playback revision still matches before applying a result.
- Preserve authorization checks, error semantics and storage formats during refactors. Keep secrets out of logs. Add a migration for schema changes and preserve existing protobuf field numbers.
- Keep list reads bounded. Avoid one query or request per item when a batch operation is available. Stream media with size and time limits. Keep network transfers outside database transactions and shared publication locks.

## Verification before committing

- For a bug fix, reproduce the failure with a regression test first. For a refactor, pin the behavior with an existing or new test and run it before and after the change. Cover relevant failures such as cancellation, stale responses and partial writes.
- When replacing an implementation, migrate its callers and remove obsolete paths, imports and temporary adapters. Search for remaining callers and review the complete diff. Do not weaken assertions, disable checks or swallow errors to make a build pass.
- Use the checks in the [client README](client/README.md#architecture-and-checks) and [server README](server/README.md#архитектура-и-проверки). Use disposable databases and synthetic media for integration tests. Report any checks you could not run.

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
