# Setting up the development environment

## Required tools

| Tool | Version | Purpose |
|---|---|---|
| Git | any recent version | Version control |
| Java | 25, a JDK on the `PATH` | The server's compiler and runtime. The build refuses an older one |
| Maven | 3.9 or later | The server's build, as `mvn`: there is no wrapper. The build refuses an older one |
| Node | 24 | The client's build and tests. Use 24, not a newer one ([below](#node-24-not-a-newer-one)) |
| pnpm | the version `packageManager` names in [`package.json`](../../../package.json) | The client's package manager, through corepack ([below](#local-setup)) |
| [buf](https://buf.build) | any recent version, on the `PATH` | Generates the protocol code. The server's build calls it from the `PATH` |
| Docker | a running daemon that Testcontainers supports | The server tests that need Kafka or PostgreSQL start them in containers |
| [Semgrep](https://semgrep.dev) | any recent version, on the `PATH`. No version is pinned | The client's security scan, `pnpm sast` and `pnpm sast:test` |
| Python | 3, as `python3` on the `PATH` | The scan above, and the gate and release scripts. They use only its standard library |
| Chromium, for Playwright | the one the installed Playwright asks for | The browser tests ([below](#local-setup)) |
| macOS or Linux | | The scripts are Bash |
| [Claude Code](https://claude.com/claude-code) | | Optional. The task workflow and the reviews use it, with the SolisCode plugin ([`CLAUDE.md`](../../../CLAUDE.md)) |

To work on the server alone, you need Git, Java, Maven, buf and Docker. To work on the client alone, you need Git, Node and pnpm, and the rest only for the checks named beside them. The browser tests start the server too, so they need the server's tools.

### Node 24, not a newer one

`package.json` accepts Node 24 or later, and a newer one can build the client. The tests need 24. On Node 26, about 70 tests of `@soliscode/app-shell` fail with `Cannot read properties of undefined (reading 'clear')`, because that Node's own `localStorage` hides the one the test environment provides.

## Local setup

1. There is nothing to install for the SolisCode parent, or for any other SolisCode library. The parent is on Maven Central, and the first build downloads the version that `pom.xml`'s `<parent>` names, 1.1.0.

2. Clone this repository:

   ```sh
   git clone https://github.com/soliscode/soliscode-webui.git
   cd soliscode-webui
   ```

   There are no git hooks to install. The checks are commands you run ([Running tests](running-tests.md)).

3. Turn on pnpm. Corepack comes with Node 24, and gives you the version the repository names:

   ```sh
   corepack enable
   ```

4. Install the client's packages, exactly as the lockfile has them:

   ```sh
   pnpm install --frozen-lockfile
   ```

   If your pnpm is set to refuse packages below a minimum age, it asks the npm registry how old each one is. If that times out on packages you already have, run `pnpm install --config.minimumReleaseAge=0`.

5. Install the browser that the end-to-end tests drive, now and after each Playwright upgrade:

   ```sh
   pnpm --filter dev-harness exec playwright install chromium
   ```

   Without it, every browser test fails at once.

### Docker on macOS, with Colima

Testcontainers looks for Docker's socket at `/var/run/docker.sock`, and [Colima](https://github.com/abiosoft/colima) puts it elsewhere. Start Colima, and set both variables in the shell that runs Maven:

```sh
colima start
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
```

`DOCKER_HOST` says where the socket is on your machine. `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE` says where it is inside Colima's virtual machine, where the containers run. Without them, the tests fail with `Could not find a valid Docker environment`, or, in the Kafka modules, with a `NoClassDefFoundError` that names `KafkaTestBroker`.

## Verify your setup

Run the quick build of the server, then the client's build:

```sh
mvn -B -P soliscode-iterate verify
pnpm build
```

The first ends with `BUILD SUCCESS`. It runs the server's unit tests, some of which need Docker. The second ends with Turbo's summary, in which every task is successful. Then run the full checks, as [Running tests](running-tests.md) says. If something fails, see [Troubleshooting](../troubleshooting.md).

## Editor setup

- **Server:** import the root `pom.xml` as a Maven project. The editor takes the Java version and the dependencies from it. Build once with Maven first, so that the generated protocol classes exist.
- **Client:** open the repository's root, and use the workspace's own TypeScript, ESLint and Prettier. Run `pnpm build` once first: a package imports the others from their `dist/`.
- **Checkstyle:** two sets of rules apply. The parent's is `soliscode/checkstyle.xml` in the jar `com.soliscode:soliscode-build-tools`, in your local Maven repository. webui's own is [`config/checkstyle/checkstyle.xml`](../../../config/checkstyle/checkstyle.xml). The build is what counts.
- An editor that compiles into `target/` can leave classes there that Maven then packages. If a build behaves oddly, run `mvn clean`.

## Environment variables

| Variable | When to set it |
|---|---|
| `DOCKER_HOST`, `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE` | When Docker's socket is not at `/var/run/docker.sock` ([above](#docker-on-macos-with-colima)) |
| `CI` | Leave it unset. The browser tests take it to mean that the server is already built, and skip building it |

Don't set a `-D` in `MAVEN_OPTS`, `MAVEN_ARGS`, `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS` or `JDK_JAVA_OPTIONS`. It would change the build without showing it.

**Never commit a secret**, and never print or change `~/.m2/settings.xml`, which may hold credentials. Git ignores `.env` and `.env.local`.

## See also

- [Building](building.md)
- [Running tests](running-tests.md)
- [Troubleshooting the development environment](../troubleshooting.md)
