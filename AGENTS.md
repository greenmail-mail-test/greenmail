# GreenMail Agent & Contributor Instructions

## Build & Test Commands

### Build from source
```bash
./mvnw clean install -Pdocker
```
- `-Pdocker` includes Docker image build (optional, omit to skip)
- Requires JDK 11+ and Maven 3.9+ to build
- **Java Compatibility**: Main sources target Java 8 bytecode (`<maven.compiler.release>8</maven.compiler.release>`). Do **not** use Java 9+ APIs (`List.of()`, `Set.of()`, `Map.of()`, `var`, etc.) in `src/main/java`. Test sources target Java 11 (`<maven.compiler.testRelease>11</maven.compiler.testRelease>`) and may use Java 11 APIs.
- Default goal is `install`

### Run tests
```bash
# All tests (unit + integration)
./mvnw clean verify

# Skip integration tests for faster feedback
./mvnw clean verify -DskipITs

# Run a specific test class (optionally scoped with -pl <module> for faster feedback;
# add -am or install greenmail-core first when testing downstream modules after core edits)
./mvnw test -pl greenmail-core -Dtest=ImapServerTest

# Run a specific test method
./mvnw test -pl greenmail-core -Dtest=ImapServerTest#testRetrieveSimple

# Run integration tests only (note: -DskipTests skips both unit and integration tests)
./mvnw verify -Dtest=none -DfailIfNoTests=false
```

### Code quality
- `maven-compiler-plugin` runs with `-Xlint`, warnings, and deprecation warnings enabled
- PMD (`./mvnw pmd:check`) and Javadoc (`./mvnw javadoc:javadoc`, failing on Javadoc errors by default) are configured in `<pluginManagement>` in `pom.xml` and gated in CI (not bound to the default local lifecycle)
- Javadoc JAR generation is attached in the `release` profile, which also invokes `maven-gpg-plugin:sign` during `verify`; use `./mvnw verify -Prelease -Dgpg.skip=true` to test the profile locally

## Architecture Overview

GreenMail is a virtual mail server for testing SMTP, IMAP, and POP3 protocols. It's structured as a multi-module Maven project:

### Core Modules
- **greenmail-core** (`artifactId`: `greenmail`): Main mail server implementation with protocol handlers (SMTP/IMAP/POP3), user management, mail storage
- **greenmail-junit4/junit5**: Test framework integration (`GreenMailRule` for JUnit 4, `GreenMailExtension` for JUnit 5)
- **greenmail-spring**: Spring Framework integration
- **greenmail-standalone**: Runnable standalone server with embedded REST management API and Swagger UI
- **greenmail-webapp**: Deployable WAR embedding GreenMail with a read-only `GET /api/configuration` endpoint and Swagger UI
- **greenmail-docker/standalone**: Docker image module (activated via `-Pdocker`)

### Key Packages in greenmail-core
- `smtp/`, `imap/`, `pop3/`: Protocol-specific implementations
- `store/`: Mail storage and retrieval
- `user/`: User and mailbox management
- `configuration/`: Server setup and configuration
- `util/`: Utilities including GreenMailUtil and Retriever for common operations

### Version Alignment
- **2.1.x**: Jakarta EE 10 (JakartaMail 2.1.x), JDK 11+ build/dependencies (main bytecode targets Java 8)
- **2.0.x**: Jakarta EE 9 (JakartaMail 2.0.x), JDK 11+ build/dependencies (main bytecode targets Java 8)
- **1.6.x**: Jakarta EE 8 (JakartaMail 1.6.x), Java 8+

## Key Conventions

### Testing
- **Unit tests**: Named `*Test.java` (or `*Tests.java` in `greenmail-junit5`) in `src/test/java`
- **Integration tests**: Named `*IT.java` in `src/test/java`
- **Test fixture**: Use `GreenMailRule` (JUnit 4) or `GreenMailExtension` (JUnit 5). Inside `greenmail-core` tests, import `com.icegreen.greenmail.junit.GreenMailRule` (deprecated for external consumers in favor of `com.icegreen.greenmail.junit4.GreenMailRule` from `greenmail-junit4`).
- **Test dependencies**: `greenmail-core` uses JUnit 4 and AssertJ only (no Mockito or Awaitility); write lightweight fakes/stubs instead of adding test dependencies
- **Assertions**: Use AssertJ (`assertThat(actual)...`, `assertThatThrownBy(...)`) exclusively—avoid `org.junit.Assert`, JUnit 3 `fail`, `@Test(expected = ...)`, and Java `assert`. Always assert the boolean return value of `greenMail.waitForIncomingEmail(...)`
- **Common setup**: `ServerSetupTest` provides pre-configured server setups (`SMTP`, `IMAPS`, `IMAP`, `POP3`, `SMTP_IMAP`, `ALL`, etc.). Start only the protocols a test actually needs (or omit `GreenMailRule` for pure unit tests). Read endpoints from the running server (`greenMail.getImap().getBindTo()`, `.getPort()`, `.getServerSetup()`, `.createSession()`, `.createStore()`) rather than hardcoding `"127.0.0.1"`, `"localhost"`, or static `ServerSetupTest.*` constants; use `.dynamicPort()` for extra servers
- **Raw sockets & STARTTLS**: Always set `socket.setSoTimeout(5000)` and an explicit `Charset` (`StandardCharsets.ISO_8859_1` for 8-bit wire protocols, `UTF_8` for UTF-8 tests)—avoid `PrintStream` and platform-default charsets. Before `STARTTLS`/`STLS` upgrades, read directly from `InputStream` (not `BufferedReader`) so lookahead buffering cannot corrupt the TLS handshake. In Jakarta Mail STARTTLS tests, always set `mail.<protocol>.starttls.required=true`
- **Shared Test Helpers (`greenmail-core`)**: Reuse the test-only helpers instead of duplicating raw `Socket`, stream-stub, handler, concurrency, or Jakarta Mail boilerplate:
  - `com.icegreen.greenmail.test`: `ImapTestClient`, `SmtpTestClient` (including `sendMessage`), and `Pop3TestClient` (extending `RawProtocolClient`, which enforces `SO_TIMEOUT`, explicit charsets, and unbuffered reads safe for `upgradeToTls()`), `SaslTestUtil` (`base64`, `plain`, `xoauth2`, `oauthBearer`), `TestSockets`, `TestStreams`, `SingleConnectionServerHarness`, `ConcurrencyTestSupport`, and `MailTestSupport` (`withRetrievedMessages`, `withSingleRetrievedMessage`, `createStartTlsSession`, `toInternetAddresses`, `defaultMultiRecipientFixture`, `sendMultipartMessageWithAttachments`)
  - Package-local IMAP helpers: `com.icegreen.greenmail.imap.RecordingImapHandler`, `com.icegreen.greenmail.imap.ImapSearchTestSupport`, `com.icegreen.greenmail.imap.commands.DelegatingMailFolder`, and `com.icegreen.greenmail.imap.commands.ImapCommandTestSupport` (`readerOf`, `executeCommand`, `assertValidStates`, `vanishingUserManager`, `deliverTextMessage`, `deliverTextMessages`, `withOpenInbox`, `withOpenFolder`, `doCommand`, `doOkCommand`)
  - Package-local store helpers: `com.icegreen.greenmail.store.StoreTestSupport` (`mimeMessage`, `rawMimeMessage`, `attributes`, `bodyStructure`, `serialize`, `createUserRoot`, `createUserInbox`) and `com.icegreen.greenmail.store.RecordingFolderListener`
  - Package-local POP3 helper: `com.icegreen.greenmail.pop3.Pop3TestSupport` (`deliverMessages`, `deliverTextMessages`, `createUserManager`)
  - Package-local SMTP helper: `com.icegreen.greenmail.smtp.SmtpTestSupport` (`captureAuthStates`, `runHandler`)
  - Do not import `com.icegreen.greenmail.test` from `examples/*Test.java` (examples must stay copy-pasteable with public APIs only)
- **Cleanup & concurrency**: Close `Socket`, `Store`, `Folder`, `Transport`, and `Retriever` via `try-with-resources`; use `@Rule TemporaryFolder` for temp files; always restore mutated JVM-global state (`System.setProperty`, `Locale`, `TimeZone`). Bound all `CyclicBarrier.await`, `Thread.join`, and `awaitTermination` calls with timeouts, assert worker completion, propagate worker exceptions to the test thread, and use `System.nanoTime()` for elapsed-time checks
- **Test placement & examples**: Add tests to an existing cohesive test class for the component/command family rather than creating one-test classes per edge case or growing monolithic `*CommandTest` files. Keep `examples/*Test.java` self-contained using public APIs only (linked from `docs/index.html`). Update `docs/implementation/protocol-rfc-index.md` if representative test class names change

For protocol-level output when diagnosing issues or running tests, enable verbose mode on the relevant `ServerSetup` with `setVerbose(true)`.

Example (JUnit 4 - used in `greenmail-core`):
```java
@Rule
public final GreenMailRule greenMail = new GreenMailRule(ServerSetupTest.SMTP_IMAP);

@Test
public void testSendAndRetrieve() throws Exception {
    GreenMailUtil.sendTextEmail("to@test.com", "from@test.com",
        "subject", "body", greenMail.getSmtp().getServerSetup());
    // assertions...
}
```

Example (JUnit 5 - provided by `greenmail-junit5`):
```java
@RegisterExtension
static final GreenMailExtension greenMail = new GreenMailExtension(ServerSetupTest.SMTP_IMAP);

@Test
void testSendAndRetrieve() {
    GreenMailUtil.sendTextEmail("to@test.com", "from@test.com",
        "subject", "body", greenMail.getSmtp().getServerSetup());
    // assertions...
}
```

### Package Organization
Each protocol handler follows a consistent pattern:
- `commands/`: Protocol command implementations and command registries/factories (`SmtpCommandRegistry`, `ImapCommandFactory`, `Pop3CommandRegistry`); IMAP command parsers (`CommandParser`, `SearchCommandParser`, `SortCommandParser`, etc.) live directly in `imap/commands/`
- `smtp/auth/`: SMTP SASL authentication state handlers
- Protocol state management and protocol handler implementations (`*Server`, `*Handler`, `*State`, `*Connection`/`*Session`)

For RFC references, protocol-version caveats, implementation entry points, and representative tests, see [the mail protocol RFC index](docs/implementation/protocol-rfc-index.md). Use it as a navigation aid, not as a claim of complete RFC conformance.

### Import Statements
Use Jakarta EE imports (not javax.*):
- `jakarta.mail.*`
- `jakarta.activation.*`
- Angus Mail implementation: `org.eclipse.angus.mail.*`

### Configuration
- Properties-based configuration via `PropertiesBasedGreenMailConfigurationBuilder`
- `GreenMailRule` (JUnit 4) and `GreenMailExtension` (JUnit 5) handle server startup/teardown
- ServerSetup objects define protocol + port combinations

## Contribution Guidelines

Before implementing changes, review [CONTRIBUTING.md](CONTRIBUTING.md):

- **Keep patches focused**: Avoid mixing unrelated changes
- **Include tests**: Every bug fix or feature should include a test case
- **Minimize dependencies**: GreenMail prioritizes being lightweight
- **Backward compatibility**: Be aware that changes may affect multiple versions/branches
- **Avoid cosmetic changes**: Refactoring and reformatting alone won't be accepted without prior discussion. Adhere to `.editorconfig` (4 spaces for Java, 2 for XML, LF line endings) and avoid reformatting untouched code.
- **Branches**: Active branches are `master` (2.1), `releases/2.0.x`, and `releases/1.6.x`

## CI/CD

The CI pipeline in `.github/workflows/ci.yml`:
- Runs on Ubuntu across Java 11, 17, 21, and 25 with `-Pdocker` enabled (plus an optional manual `workflow_dispatch` Windows Java 25 job without `-Pdocker`), followed by `javadoc:javadoc` and `pmd:check` gates
- Runs on push to `master`, `releases/2.0.x`, `releases/1.6.x`, and all PRs (ignoring `**/*.md` and `docs/**` changes)
- Uses Maven caching for faster builds
