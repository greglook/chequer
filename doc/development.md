# Development

Basic instructions for working on Chequer. Requires [Jolt](https://github.com/jolt-lang) on your `PATH`; `cljstyle` and `clj-kondo` are optional but expected to be clean before committing.

The first run of any Jolt command fetches and compiles the git dependencies, which can take a few minutes.

## Dev REPL

Start a Jolt REPL:

```sh
bin/repl
```

## Dev server

Run the app on `localhost:3000` using the dev config in `dev/config.ini`:

```sh
bin/run server
```

State is kept (the SQLite database) under `dev/state/`. Arguments are passed through to `chequer.main`, which
takes a subcommand:

- `server` runs the server.
- `validate` checks that the config, database and auth settings are ready for the server, exiting with status 1 if not.
- `migrate` applies pending migrations to the configured database and lists the ones applied.
- `backup DEST` writes a copy of the configured database to the file `DEST`, refusing to overwrite it.
- `version` prints the version, which is `dev` when running from source.

```sh
bin/run migrate
bin/run backup dev/state/backup.db
```

## Unit tests

Run the unit tests with the Cognitect test runner:

```sh
bin/test
```

Arguments are passed through to the runner, for example to run a single namespace or test:

```sh
bin/test -n chequer.auth.middleware-test
bin/test -v chequer.auth.middleware-test/single-mode-resolves-the-owner
```

Slow tests tagged `^:load` are skipped unless the arguments choose what to include. The load test opens 50
SSE streams against a real server and checks every stream sees every update:

```sh
bin/test -i :load
```

## Code style

Validate code style with `cljstyle`:

```sh
# print non-conforming files and diffs
cljstyle check

# rewrite files to correct issues
cljstyle fix
```

The project's formatting rules are configured in `.cljstyle`.

## Linting

Run static analysis using `clj-kondo`:


```sh
clj-kondo --lint src test
```

The linting rules are configured in `.clj-kondo/config.edn`.

## Emoji

The icon picker searches the emoji in `resources/chequer/emoji.txt`, generated from Unicode's emoji list and
the search keywords in its CLDR project. To update it for a new Unicode release, raise the CLDR release in
`bin/build` and run:

```sh
bin/build update-emoji
```

The same names and keywords decide which emoji are suggested for a title, and which one a new plan, list, section, or
task gets when it's created without an icon. When an everyday word doesn't find or suggest a fitting emoji, add it to
`resources/chequer/emoji-aliases.txt`, which is edited by hand. An alias counts as a sure match, so it can also be
chosen as an icon automatically.

## Building

Compile the project into a stand-alone binary:

```sh
# compile project
bin/build release

# remove build files
bin/build clean
```

The binary is written to `target/release/chequer`. Static assets and migrations are embedded in it, so it
runs from any directory. To build the container image instead:

```sh
bin/build image [--push]
```

The version baked into the binary comes from the repository's tags: `1.0.0` when building the commit with that
tag, or something like `1.0.0-3-gabc1234` for the third commit after it, with `-dirty` added if there are
uncommitted changes. `bin/build version` prints it. The container
build can't see the repository, so a plain `podman build` reports its version as `unknown` unless it's passed
`CHEQUER_VERSION` and `CHEQUER_COMMIT` build arguments, as `bin/build image` does.

See [operations.md](operations.md) for running and configuring either one.

## Releasing

Record notable changes under `[Unreleased]` in `CHANGELOG.md` as they're made. When they're ready to release,
start from an empty working copy on top of them and prepare the new version:

```sh
bin/build prep-release 1.2.3
```

This moves the unreleased changes under a heading for that version, commits the changelog, and tags the commit. It
refuses if there are no unreleased changes or the version isn't newer than the last one. Nothing is pushed, so check
the result, then push it:

```sh
jj bookmark set main -r 1.2.3
jj git push --remote github --bookmark main --tag 1.2.3
```

The tag makes the `image` workflow publish the container image as `1.2.3` and `latest`.
