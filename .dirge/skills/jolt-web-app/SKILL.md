---
name: jolt-web-app
description: Build/extend a Jolt (Clojure on Chez Scheme) ring web app with ring-chez-adapter, hiccup and Datastar SSE; project layout, deps, testing, and Jolt quirks.
---

# Jolt web app (ring-chez-adapter + hiccup + Datastar)

## Learning Jolt APIs
- Don't probe the jolt binary (strings, all-ns) — user rejects that. Clone sources instead:
  - jolt-lang/examples repo (shallow clone to /tmp): `ring-app` (Integrant, ring-defaults, SQLite via jolt-lang/db), `glimmer-datastar` (datastar + SSE), `reactive-dashboard` (multi-ns test runner).
  - jolt-lang/ring-chez-adapter at tag v0.8.0: `src/ring_chez/adapter.clj` (`run-server` opts docstring), `src/ring_chez/sse.clj`.
- Datastar wire format: `sdk/ADR.md` in starfederation/datastar. Vendor `bundles/datastar.js` from a release tag into `resources/public/js/`.

## deps.edn shape
```clojure
{:paths ["src" "resources"]
 :deps {jolt-lang/ring-chez-adapter {:git/url "https://github.com/jolt-lang/ring-chez-adapter"
                                     :git/tag "v0.8.0"
                                     :git/sha "87e637e2ce3b6d25fee67b8bf86cd7595eea30a4"}
        weavejester/hiccup {:git/url "https://github.com/weavejester/hiccup"
                            :git/sha "b6b12097ba973141fe87c1b4d6a27ddcce5d5929"}}
 :jolt/build {:embed ["resources"]}
 :aliases {:test {:extra-paths ["test"] :main-opts ["-m" "<app>.core-test"]}}
 :tasks {serve {:doc "run the server" :main-opts ["-m" "<app>.core"]}
         test  "jolt -M:test"}}
```
- Git deps need full SHAs. First run fetches deps into ~/.jolt/gitlibs and is slow — use long timeouts (≥900s).
- `jolt run` is a builtin command, so name the server task `serve`.

## Library quirks (verified under jolt 0.8.23)
- JSON: add `org.clojure/data.json` (git sha 1fce9070ee851f49a6c4ce6e1c0bb0db4d7594a0). It needs jolt-lang/time loaded first (require tick.core / jolt.time before it).
- clojure.jdbc `insert!` doesn't quote column names, so pass `{:entities #(str \" % \")}` when a column is a reserved word (e.g. "order").
- Malli: put `:error/message` on each `[:fn]` child. On an `[:and]` wrapper it humanizes to "unknown error". `:decode/string` fns also get nil.
- core.async: `offer!` is non-blocking (useful for a broker fan-out to SSE chans). `>!!` on a closed chan returns false.
- Ring request :body from ring-chez is a ByteArrayInputStream (or nil); slurp it. Tests can pass `(ByteArrayInputStream. (.getBytes s "UTF-8"))`.
- AOT cache (~/.jolt/aot-cache/<ver>/v1/) does NOT invalidate a ns whose macro lists resource files at compile time. After adding such a file, delete that ns's cached entries (`find ... -name '<ns>-*' -not -name '<ns>-test*' -delete`), with user approval.

## Datastar v1 details (check against the source in starfederation/datastar library/src)
- Use `data-init="@get('/x/stream')"` (not data-on-load) and `data-on:click`/`data-bind:name`.
- @post/@put send signals as a JSON body by default. `{contentType: 'form'}` sends the closest form urlencoded.
- Responses: 204 = no-op; text/html patches elements; text/event-stream handles SSE events.
- No execute-script event: send `datastar-patch-elements` with `mode append`, `selector body`, `elements <script data-effect="el.remove()">...</script>`.
- Datastar bundle source of truth: `sdk/ADR.md` for the wire format, `library/src/plugins/actions/fetch.ts` for request behavior.

## Testing with cognitect test-runner
- Add `io.github.cognitect-labs/test-runner` (git tag v0.5.1, full sha) under the :test alias :extra-deps and make bin/test `exec jolt -M:test -m cognitect.test-runner "$@"`; then `bin/test -n my.ns-test` runs one namespace. Missing src ns shows as FileNotFoundException "Could not locate x.jolt (or .clj/.cljc)" — that is the red step in TDD.
- Check the real exit status: `bin/test > log 2>&1; echo exit=$?` (not through `| tail`).
- SQLite tests: temp file path under java.io.tmpdir, delete the file and its -wal/-shm/.bak siblings afterwards.

## SQLite via jolt-lang/db
- `(:require [db.jdbc] [jdbc.core :as jdbc])` in that order. Writer connection behind `locking`, reader pool in an atom; `jdbc/atomic-apply` for tx; `{:returning true}` on insert!; migrations keyed on PRAGMA user_version with `VACUUM INTO` backup.
- `(into [:map ...])` with one arg throws in Jolt; build vectors literally.

## Adding libs / probing
- Probe a lib before building on it: write /tmp/probe.clj with `(require ...)` + printlns, run `jolt -M:test -e '(load-file "/tmp/probe.clj")'` (first run slow, then ~10s).
- Pins known to load: jolt-lang/db (SQLite via `db.jdbc` + `jdbc.core`), io.github.jolt-lang/time (tick), metosin/malli, org.clojure/tools.cli, cognitect-labs/test-runner. Copy the SHAs from /tmp clones of jolt-lang/examples `ring-app/deps.edn`; for annotated tags use the peeled (`^{}`) SHA from `git ls-remote`.
- jdbc: require `db.jdbc` before `jdbc.core`; `jdbc/connection "sqlite:path"`; `fetch` for row-returning PRAGMAs, `execute!` otherwise; `jdbc/atomic` = `atomic-apply` with rollback on throw; `VACUUM INTO ?` works with a param.
- ring-chez adapter `run-server` takes `:host` (default loopback) and `:port`.

## Resources in built binaries (`jolt build`)
- `:jolt/build {:embed ["resources"]}` in deps.edn embeds resources. In the built binary, `(io/resource "dir/file.sql")` works and can be slurped, but `(io/resource "dir")` returns nil, so you can't list directories at runtime. Under `jolt run`/`bin/test` you get a `file:` URL and `.listFiles` works.
- To get a directory listing: use a macro that lists the files at compile time (`(defmacro file-names [] (vec (sort (map #(.getName %) (.listFiles (io/file (io/resource dir)))))))`), then slurp each file at runtime by its full resource path. Verified in both `jolt run` and a built binary.
- Verify a build: `jolt build -m app.main -o /tmp/x/app` (about 7s for a small app; allow a long timeout for the real app), then run it from `/` with a /tmp config so that resources can't come from the CWD.
- `rm -rf` is denied by the permission config. Leave /tmp scratch dirs where they are, or ask the user.

## SQL migrations as resource files (Chequer pattern)
- One file per migration: `resources/<app>/migrations/<yyyymmdd>-<nnn>-<slug>.sql`. `nnn` is the version after the migration, matched by `#"\d{8}-(\d{3})-[a-z0-9]+(?:-[a-z0-9]+)*\.sql"`, and a bad name throws ex-info.
- jolt-lang/db sqlite `execute!` runs only the FIRST statement of a multi-statement string, and it does so silently. So split each file into statements: drop whole-line `--` comments, then split on `;[ \t]*(?:\n|$)` (a semicolon at the end of a line). Then `;` inside string literals is safe, and so is a trigger body whose inner `;` sits mid-line (`BEGIN SELECT RAISE(ABORT,'x'); END;`).
- Tests: parse unit tests (statement split, version, malformed names), versions consecutive from 1, files in sorted order, and the existing migrate! tests still pass.

## Live updates with glimmer-datastar (preferred over hand-rolled SSE/broker)
- Dep: `jolt-lang/glimmer-datastar` tag v0.1.7 sha 2c8024eb6c05282ea9a062942b28af1cd3c9bd09 (pulls glimmer, data.json, jolt-lang/time transitively). Source: clone github.com/jolt-lang/glimmer-datastar; example in jolt-lang/examples `glimmer-datastar`.
- Model: server state in `glimmer.ratom` atoms (glimmer.ratom rebinds clojure.core deref/swap!/reset!). An SSE request renders the handler under a watcher; every ratom dereffed subscribes the stream, and a swap re-renders it on the next tick (`:tick-ms` 15), sending `datastar-patch-elements` only when the HTML changed. Slow clients get only the newest frame.
- API: `(ds/scheduler)`/`(ds/stop! sched)`, `(ds/wrap-datastar handler {:scheduler s})`, `(ds/init-opts {:selector "#live"})` (attrs for the root div: opens `@get` to the same URL with `?datastar-sse=true&datastar-selector=%23live`), `(ds/patch-elements-event html selector mode)` → event string, `ds/patch-signals`. Request keys: `:jolt.datastar/sse-request`, `:jolt.datastar/signals`.
- No separate /stream route: page handler checks `:jolt.datastar/sse-request` and returns just the fragment (as text/html body); otherwise the full page. SSE response Content-Type is `text/event-stream; charset=utf-8`; body is a channel.
- DB-backed pattern (Chequer `chequer.live`): a revision ratom per topic (`[:plan id]`), created on first deref; mutations put `:topics` in response metadata and middleware `swap! inc`s the existing cells. Page handler derefs `@(live/cell l topic)` before rendering from the DB.
- Pitfalls: wrap-datastar slurps the body of Datastar requests (`datastar-request: true`) for signals, so buffer the body (slurp → StringReader) and hand handlers a fresh reader. Malformed JSON there throws from inside wrap-datastar → catch it (only if the inner handler wasn't reached) and answer 400. Put wrap-datastar outermost so each SSE re-render reruns auth. A deleted resource's SSE render can return a self-removing `<script>` redirect fragment.
- Reading the lib source locally: jolt gitlibs are checked out under `~/.local/state/clojure/gitlibs/jolt/https___github.com_jolt-lang_<repo>/<sha>/` (not `~/.gitlibs/libs`); glimmer-datastar is `src/jolt/datastar/core.clj`. Signals are parsed only with header `datastar-request: true` (GET from the `datastar` query param, other methods from a JSON body or the `datastar` form field).
- datetime-local inputs with tick: `(t/date-time "2026-03-01T09:30")` parses (seconds optional); bad input throws a generic Exception, so catch Exception. To epoch ms in the viewer's zone: `(inst-ms (t/instant (t/in (t/date-time s) tz)))`; back to an input value: `(t/format (t/formatter "yyyy-MM-dd'T'HH:mm") (t/in (t/instant ms) tz))`.
- Fine-grained streaming: render with `jolt.datastar.html` (in glimmer-datastar; ns docstring documents everything), not hiccup2. `[f a b]` is a cached component, and a component whose root element has an id (e.g. `[:li {:id (str "task-" id)} ...]`) is a part, so the stream sends only the parts that changed. Pure fns of args plus the ratoms they read. hiccup2 throws "<fn> is not a valid element name" on component vectors. Escaping differs from hiccup2 (`'` becomes `&#39;`, not `&apos;`), so update assertions on escaped text. Use the lib's `raw` in place of `h/raw`.
- Testing: call handler with `:query-string "datastar-sse=true"`, take frames from `(:body r)` with `(first (async/alts!! [ch (async/timeout 2000)]))`, swap the ratom, take the next frame; close the channel and `ds/stop!` the scheduler in `finally`.

## Ring-core middleware under Jolt (verified, Chequer)
- Ring's own middleware is pure Clojure and runs unchanged: add `ring/ring-core {:mvn/version "1.15.4"}` and `ring/ring-codec {:mvn/version "1.3.0"}` to deps.edn. `wrap-params` (`:query-params`, `:form-params`, `:params`, string keys) and `wrap-cookies` (`(get-in req [:cookies "tz" :value])`, URL-decoded) work. Source is in `~/.m2/repository/ring/ring-core/<ver>/*.jar` if you need to read it.
- wrap-params consumes a urlencoded body; slurping it again throws "Stream closed" (jolt streams, StringReader and ByteArrayInputStream alike). Read `:form-params` for form posts and slurp the body only for JSON. It also merges into `:params`, so check that it doesn't clobber route params (router `:params` is set later, inside).
- `wrap-resource`/`wrap-content-type` pass tests but FAIL in `jolt build` binaries with embedded resources ("No matching field found: openConnection for class java.net.URL"). Keep a custom `io/resource` + `slurp` static middleware. Always smoke-test the built binary with curl for anything touching static files or resources.
- Smoke-test recipe that worked: `(cd /tmp && (timeout 40 /tmp/cq/app --config c.ini > out.log 2>&1 &)); sleep 4; curl -m 5 ...`. Bash tool `background` mode and a foreground launch (hung until the 900s timeout) did not work.

## Server / handler
- `(adapter/run-server handler {:port p})` returns a handle and serves on background threads; binds 127.0.0.1 by default (`:host`).
- Keep -main alive: `(jolt.host/block-sigint) (jolt.host/park-until-interrupt) (adapter/stop-server server)`.
- Static file: `(slurp (io/resource "public/js/datastar.js"))`.
- SSE: response body may be a core.async channel. Use `ring-chez.sse/event-response ch` and `sse/format-event {:event "datastar-patch-elements" :data (str "elements " html)}`; close the channel to end the stream.
- Middleware is plain fn wrapping; time with `System/nanoTime`. Log with `clojure.tools.logging` (see "Logging" below), not println to *err*.

## Logging (clojure.tools.logging on jolt)
- The upstream org.clojure/tools.logging git dep does NOT load under jolt, and the library isn't built in ("Could not locate clojure/tools/logging"). Use the jolt port under the same coord: `org.clojure/tools.logging {:git/url "https://github.com/jolt-lang/logging" :git/tag "v0.0.2" :git/sha "ec6747e55583118d881faf4ab41e68d7e587ce4c"}` (as in jolt-lang/examples ring-app/deps.edn). Don't probe by cloning; check the examples repo first.
- Same API (`log/info`, `log/error`, `logf`, `spy`, `with-logs`); stderr backend prints `LEVEL ns - message` at :info and above (debug/trace suppressed; rebind `clojure.tools.logging.impl/*level*`).
- Testing log output: bind `log/*logger-factory*` to a `reify clojure.tools.logging.impl/LoggerFactory` (`name`, `get-logger`) returning a `reify Logger` (`enabled?`, `write! [_ level throwable message]`) that conj's `[level message]` into an atom; assert on level and message (no trailing newline). Capturing `*err*` no longer works because the backend writes via `__eprint`.
- cljstyle wants blank lines between multi-line reify methods and arg vectors on their own line; check with `cljstyle check` and fix by hand.
- Keep user-facing CLI output (help, migrate results) as println; log only operational events.

## Testing
- clojure.test; call the handler directly with `{:request-method :get :uri "/" :headers {}}`. For SSE, `async/<!!` on `(:body r)`; returns nil after close.
- Test ns `-main` runs `run-tests` and throws `ex-info` when fail+error > 0 (non-zero exit).
- Capture stderr from plain println with `(binding [*err* (java.io.StringWriter.)] ...)`; for tools.logging output use the `*logger-factory*` binding instead.
- Run `bin/test` unpiped so the exit status is real, or check `${PIPESTATUS[0]}` under bash.
- Smoke test: start the server (`bin/run`, or the built binary with a /tmp config) as a background shell, poll the port with an HTTP client until it answers, request the SSE route without buffering, read the shell output for log lines, then kill the shell.

## Resources in built binaries (verified, jolt 0.8.23)
- `:jolt/build {:embed ["resources"]}` embeds resources in `jolt build` output. In the binary, `(io/resource "dir/file.sql")` + `slurp` work, but `(io/resource "dir")` returns nil, so you can't list a directory at runtime.
- To list them anyway, use a macro that runs at compile time: `(defmacro list-files [] (vec (sort (map #(.getName %) (.listFiles (io/file (io/resource dir)))))))`, then slurp each name at runtime (or inside a `delay`). Check it with a real `jolt build -m app.main -o /tmp/x/app` and run it from `/`, using a config and DB under /tmp.
- jolt-lang/db sqlite `execute!` runs only the FIRST statement of a multi-statement string and silently ignores the rest. Split SQL files yourself, e.g. on `;[ \t]*(?:\n|$)` after dropping whole-line `--` comments. Trigger bodies must keep their inner `;` mid-line.
- Private fns are testable via var: `(#'db/parse-migration-name "...")`.

## CLI subcommands (tools.cli)
- `cli/parse-opts` puts the subcommand and its positional args in `:arguments`, and options may appear before or after them. Destructure `[command & more]`, validate the count of `more` per command, and keep `parse-args` pure, returning `{:command .. :config .. :dest ..}`, `{:help ..}` or `{:errors [..]}`, so it can be unit-tested. `-main` does the dispatch and calls `System/exit 1` through a `fail` helper.
- Manually smoke-test every subcommand with `jolt -m app.main -c /tmp/x.ini CMD`. Check the exit codes (`echo $?`), the already-exists and missing-DB errors, and `server` (start it in the background, request it, send SIGINT, expect exit 130).
- `VACUUM INTO` fails if the target exists. Check `.exists` first and throw a clear error, so a backup never overwrites a file.

## Quirks
- `re-matches` returns `[whole g1 g2 ...]`; destructure with a leading `_`. An off-by-one here showed up as a tick parse error ("could not parse LocalDate").
- A threaded `->>` step that needs the value somewhere other than last: `(#(str/split % re))`.
- hiccup2 escapes `'` as `&apos;` in attributes: `data-on:click="@get(&apos;/hello&apos;)"` — assert on the escaped form.
- Calling an undefined var through an ns alias fails at runtime with "Unknown class <alias>" (normal TDD red step).
- No real Java interop (shimmed java.* subset only); regex engine is irregex.

## Library landscape (verified from jolt-lang sources)
- SQLite: `jolt-lang/db` (clone github.com/jolt-lang/db; README, no src/ dir at top). `(require '[db.jdbc])` BEFORE `jdbc.core`; `(jdbc/connection "sqlite:path")`; `fetch`/`fetch-one`/`execute!`/`insert!`/`atomic` (nested savepoints). No last-insert-id: use `{:returning true}` on insert. Queries are strings/sqlvecs or honeysql (`honey.sql/format`). See examples `ring-app/src/app/db.clj`. System SQLite 3.53 has FTS5.
- Time: `io.github.jolt-lang/time` (tick-style). JSON: `clojure.data.json` (used by glimmer-datastar). Crypto: `jolt-lang/jolt-crypto` (`digest`, `hmac`, `random-bytes`, `aes-cbc`, `pkey-verify`, `parse-x509`). HTTP client: `jolt-lang/http-client` (clj-http-lite). Router: `jolt-lang/router` (reitit; needs JOLT_FEATURES=clj + many deps — Chequer chose a hand-rolled router instead).
- Markdown: examples `commonmark-app/src/app/commonmark.clj` is a dependency-free renderer to vendor (needs hardening: escape raw HTML, allow-list link schemes). markdown-clj needs shims and passes raw HTML.

## ring-chez-adapter facts (v0.8.0)
- Cloning with `-b v0.8.0` warns the tag isn't a commit but checks out 87e637e — fine.
- `:strategy :threads` (default): fixed pool of `:worker-threads` (= core count); each open SSE stream / idle keep-alive pins a worker, so a few open pages exhaust it. `:fibers` = go block per connection on a poll thread; use it for SSE-heavy apps.
- Other opts: `:host` (default loopback), `:keep-alive-timeout-ms` 30000, `:max-request-bytes` 1 MiB, `:max-header-bytes` 8192, `:trust-proxy N` (peer addr kept at `:ring-chez/peer-addr`), `:remote-addr` from accept().
- Channel body = chunked stream; on client disconnect the channel is closed, so `sse/send!` / `>!!` returns false — use that to drop dead subscribers. Middleware ns: `ring-chez.middleware.{gzip,static,proxy,multipart}`. README "Streaming responses"/"Server-Sent Events" sections (~line 505) document this.

## Testing with cognitect test-runner
- Add `io.github.cognitect-labs/test-runner` (git tag v0.5.1, full sha) under the `:test` alias `:extra-deps` + `:extra-paths ["test"]`; run `jolt -M:test -m cognitect.test-runner [-n ns]` (wrap in `bin/test`). It finds `test/**/*_test.clj`, so no hand-written `-main`. Check the real exit status (`${PIPESTATUS[0]}`), not `| tail`.
- A test requiring a missing ns fails with "Could not locate x/y.jolt (or .clj/.cljc)" — that is the TDD red step.
- The server entry is `bin/run` = `jolt -m <app>.main "$@"`; block with `(jolt.host/block-sigint)` + `(jolt.host/park-until-interrupt)`, then stop cleanly. In smoke tests stop the server with a plain `kill <pid>`; backgrounding servers inside one bash tool call can hang the call, so start it, then inspect in a separate call.

## SQLite via jdbc.core (verified)
- `jdbc/connection "sqlite:<path>"`; PRAGMAs via `jdbc/execute!` (journal_mode=WAL, foreign_keys=ON, busy_timeout=5000) work per connection; `fetch-one` on `PRAGMA busy_timeout` returns key `:timeout`.
- `jdbc/atomic-apply conn (fn [tx] ...)` is the function-style transaction (rolls back on throw); `jdbc/atomic` is the body macro. `locking` on an Object works across futures.
- `VACUUM INTO ?` accepts a sqlvec param (pre-migration backups). `PRAGMA user_version = N` cannot take a param, so build the string.
- Gotchas: `(into [:map ...])` with one arg throws ArityException in Jolt (no 1-arity `into`); just use the vector. When smoke-testing static handlers for path traversal, pass the path-as-is flag to the HTTP client, since clients normalize `/js/../x`; the handler should use a regex allow-list on flat file names.
- malli works (`m/explain`, `me/humanize`, `:multi` with `:dispatch`); tools.cli `parse-opts` works.

## Time zones and IP parsing quirks (tick on Jolt)
- `tick.core/zone` / `t/in` accept any syntactically valid region ("Nope/Zone"); `(t/zone "")` throws IndexOutOfBounds, `"../../etc"` throws. Validate user-supplied zones with `(.contains (ZoneId/getAvailableZoneIds) id)`.
- `(t/instant ms)` works for epoch ms, not for LocalDate. Format: `(t/format (t/formatter "EEE d MMM yyyy, HH:mm") (t/in (t/instant ms) "UTC"))`.
- `InetAddress/getByName` performs DNS on non-literals; gate with an IP-literal regex before using it for CIDR checks. `.getAddress` returns bytes (as signed? compare via vec/bit-and with 0xff masks).
- Middleware ordering: when adding an Origin/CSRF check or auth middleware, existing handler tests that POST without Origin start returning 403; update them to send a matching Origin.
- Spiking: write a scratch file to /tmp and run `jolt -M -e '(load-file "/tmp/spike.clj")'` to probe library behavior quickly before writing the tests.
- Don't leave the app's runtime files (chequer.db*, *.ini) staged: smoke-test with a config under /tmp and kill the server afterwards (`pkill -f`; verify with pgrep).

## Test runner, lint and format
- Prefer a `bin/test` wrapper (`exec jolt -M:test -m cognitect.test-runner "$@"`, with a `:test` alias adding the `test` path and the cognitect-labs/test-runner git dep). `jolt test` only works if deps.edn has a `:tasks` map; otherwise it errors "unknown command or task: test", and bare `jolt -M:test` just opens a REPL. Check exit status with `bin/test > /tmp/out 2>&1; echo $?`, not via pipes.
- `cljstyle check|fix` (config `.cljstyle`; add `{#"(^|/)with-.*" [[:block 1]]}` indents for with-* macros) and `clj-kondo --lint src test`.
- Macros that bind symbols (e.g. `with-tx [tx db]`) need `:lint-as {my.ns/with-tx clojure.core/let}` in `.clj-kondo/config.edn`; `jolt.host` needs `:unresolved-namespace {:exclude [jolt.host]}`.
- With `:shadowed-var` on, don't name params `name`/`handler` when they shadow core vars or the enclosing defn; use `user-name`, `next-handler`, or destructure `{route-handler :handler}`.
- Edit files with the edit/write tools, never python/sed via bash (user objected).

## CI (GitHub Actions) for a Jolt app
- Chequer's workflow lives at .github/workflows/ci.yml (migrated from .gitea/workflows). It triggers on push to main plus pull_request (to avoid duplicate runs on PR branches); a `changes` job (dorny/paths-filter) gates parallel test, style, and lint jobs on ubuntu-latest.
- Install jolt by piping jolt's own install script (raw.githubusercontent.com/jolt-lang/jolt/main/install) into bash with the args --dir $HOME/.jolt --version vX.Y.Z --checksum SHA256, then append $HOME/.jolt to $GITHUB_PATH. Script flags: --dir, --download-dir, --version, --checksum, --repo. The checksum comes from the release asset jolt-vX.Y.Z-x86_64-linux.tar.gz.sha256. jolt-lang/db's own .github/workflows/tests.yml installs jolt the same way.
- The jolt binary is dynamically linked against libuuid. apt packages: git liblz4-1 zlib1g libtinfo6 libsqlite3-0 libuuid1 (git is needed to fetch the git deps). GitHub's hosted runners have passwordless sudo and unzip, so call `sudo apt-get` directly.
- Cache git deps at ~/.local/state/clojure/gitlibs, keyed on hashFiles('deps.edn').
- Lint job: download the static cljstyle build (cljstyle_VER_linux_amd64_static.zip from greglook/cljstyle releases) and clj-kondo-VER-linux-amd64.zip (its tag has a v prefix), installing unzip if it's missing. Pin the same versions as the local tools.
- Local checks: parse the YAML with python3 (ruby isn't installed, and PyYAML loads the on: key as True), install jolt into a mktemp dir and run jolt --version, and run cljstyle and kondo. Only the real runner can fully confirm the workflow.

## Verification
Note (Chequer): `jolt test` only exists if deps.edn defines a `:tasks` map; otherwise it fails with "unknown command or task: test", and `jolt -M:test` alone just opens a REPL that runs nothing. Preferred setup: a `:test` alias with `:extra-paths ["test"]` plus cognitect-labs/test-runner (pinned by `:git/sha`), and a `bin/test` wrapper doing `exec jolt -M:test -m cognitect.test-runner "$@"` (`-n my.ns-test` runs one namespace). Judge success from the "Ran N tests... 0 failures, 0 errors" line. The bash tool runs bash, not zsh, so get the real status with `bin/test 2>&1 | tail -15; echo EXIT ${PIPESTATUS[0]}` (verified). Echo each linter's `$?` separately too: `cljstyle check src test; echo STYLE $?; clj-kondo --lint src test; echo KONDO $?`.

Domain namespaces (Chequer): a new `chequer.data.<x>` reuses the helpers and malli schemas in chequer.data.plans (clean, fetch-existing/fetch-row, update-row!, next-rank, Title/Description/Icon) rather than duplicating them. Every mutation records an event and touches live topics. When writing a large new file with the write tool, always include `content`; a call without it gets rejected.

When a function/middleware signature changes (e.g. `wrap-auth` gaining a construction-time config arg), grep every call site in src and test, update all in one pass, and re-run the whole suite. Use the edit tools rather than a bash python3 heredoc, which leaves the harness with no recorded file mutations.

Original note:
`bin/test` (or `jolt test` on older scaffolds) — expect "0 failures, 0 errors" and exit 0.
