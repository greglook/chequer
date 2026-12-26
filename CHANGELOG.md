Change Log
==========

All notable changes to this project will be documented in this file, which
follows the conventions of [keepachangelog.com](http://keepachangelog.com/).
This project adheres to [Semantic Versioning](http://semver.org/).


## [Unreleased]

...


## [0.1.0] - 2026-12-26

First stable release.

### Added
- Plans are reusable patterns of tasks, and lists hold the tasks to check off.
  Start a list blank, or from one or more plans merged together.
- Tasks can be pending, completed, or skipped, with due dates and assignees.
  They can be arranged into collapsible sections and reordered by dragging.
- Lists and plans can be private to their creator, and made public later.
- Pages update live for everyone viewing them, and every change is recorded in
  a history.
- Plans, lists, sections, and tasks can have emoji icons, suggested from their
  titles or chosen in a searchable picker.
- Full-text search across plans, lists, and tasks.
- Single-user, reverse proxy, and OIDC authentication modes.
- Commands to run the server, validate its setup, migrate and back up the
  database, and print the version.
- Prometheus metrics at `/metrics`, and a health check at `/healthz`.
- Container images published to `ghcr.io/greglook/chequer`.


[Unreleased]: https://github.com/greglook/chequer/compare/0.1.0...HEAD
[0.1.0]: https://github.com/greglook/chequer/releases/tag/0.1.0
