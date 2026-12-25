# Chequer

Chequer is a checklist app that provides a simple way to manage and track lists of tasks that need to be completed.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="doc/img/list-dark.webp">
  <img src="doc/img/list-light.webp" width="700" alt="A camping trip list with completed, pending and skipped tasks in sections. One task is expanded to show its due date, assignee and description.">
</picture>

- **Plans** are reusable patterns of tasks, such as a packing list or a house-cleaning routine, optionally
  arranged into sections.
- **Lists** hold the tasks you actually check off. Start one blank or from one or more plans; plans are merged
  together and duplicate tasks are skipped. A list is a copy, so later edits to a plan never change it.
- **Tasks** move between pending, completed, and skipped, with due dates and assignees.
- Plans and lists are shared with everyone, unless you make them private when you create them. You can make a
  private one public later, but not the reverse.
- Every page updates live for everyone viewing it, and every change is recorded in a per-plan and per-list
  history.
- Plans, lists, sections, and tasks can each have an emoji icon. New ones get an icon that suits their title when
  there's a good match, and a searchable picker suggests others.
- Full-text search covers plans, lists, and tasks.

Chequer runs as a single binary with a SQLite database. It's written in [Jolt](https://github.com/jolt-lang/jolt),
a dialect of Clojure, with server-rendered HTML and [Datastar](https://data-star.dev/), so there's no frontend
build.


## Screenshots

The list index shows progress and what's due next. Private lists are marked, and only you can see them.

<img src="doc/img/lists.webp" width="700" alt="The list index, with each list's icon, due date and progress bar, one marked private and one done.">

Plans hold the tasks you do again and again, arranged into sections.

<img src="doc/img/plan.webp" width="700" alt="A camping trip plan with a description, tasks and a button to start a list from it.">

Start a list from any number of plans, merged in the order you choose, and make it private if you like.

<img src="doc/img/new-list.webp" width="700" alt="The new list form, with the private box checked and two of the plans selected.">

The icon picker suggests emoji that suit the title, and it all works on a phone too.

<img src="doc/img/icon-picker.webp" width="400" alt="The emoji picker open on a new plan called Pack for the beach, suggesting a beach umbrella first."> <img src="doc/img/phone.webp" width="280" alt="A private list on a phone, with its menu open to archive it, make it public or delete it.">


## Quick Start

With a container:

```sh
docker run -d --name chequer -p 3000:3000 -v chequer-data:/data ghcr.io/greglook/chequer:dev
```

Or build the binary (this requires Jolt) and run it with the example config:

```sh
bin/build release
cp config.example.ini config.ini
target/release/chequer server
```

Then open <http://localhost:3000>. Both start in single-user mode with no login.


## Documentation

- [Operations](doc/operations.md) covers installation, the configuration reference, the auth modes (single user,
  reverse proxy, and OIDC), metrics, backups, and upgrading.
- [Development](doc/development.md) explains how to run, test, and build from source.
- [Design](doc/design.md) describes the data model and architecture.
