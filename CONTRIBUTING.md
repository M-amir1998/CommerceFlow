# Contributing

CommerceFlow is a personal learning and portfolio project, but issues and pull requests are
welcome.

## Before opening a pull request

```bash
./mvnw spotless:apply   # format with google-java-format
./mvnw verify           # unit tests, ArchUnit, SpotBugs, coverage report
./mvnw -Pintegration verify   # if you changed persistence or messaging code (needs Docker)
```

- Keep business rules in `domain/` packages free of Spring, JPA and Jackson. ArchUnit enforces this.
- Every invariant needs a test. Concurrency claims need a real PostgreSQL test, not H2 and not mocks.
- Never relax an assertion, disable a test or add a broad `catch` to make the build pass. If a
  test cannot run in your environment, say so in the pull request.
- Use [Conventional Commits](https://www.conventionalcommits.org/) subjects, e.g.
  `feat(inventory): ...`, `fix(orders): ...`, `docs: ...`.
- Do not commit secrets, `.env` files, real personal data, build output or large binaries.
- CI runs on Jenkins (`Jenkinsfile`). Do not add GitHub Actions workflows.

## Architecture changes

Significant decisions get an ADR in `docs/adr/` (context, decision, consequences).
