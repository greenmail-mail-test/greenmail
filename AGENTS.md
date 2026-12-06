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
- PMD plugin is configured in `<pluginManagement>` in `pom.xml` (`./mvnw pmd:check`; not bound to the default lifecycle or CI)
- Check Javadoc locally with `./mvnw javadoc:javadoc` (Javadoc JAR generation is attached in the `release` profile, which also invokes `maven-gpg-plugin:sign` during `verify`; use `./mvnw verify -Prelease -Dgpg.skip=true` to test the profile locally)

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
- **Assertions**: Use AssertJ (`assertThat()`) for readable assertions
- **Common setup**: `ServerSetupTest` provides pre-configured server setups (`SMTP`, `IMAPS`, `IMAP`, `POP3`, `SMTP_IMAP`, `ALL`, etc.)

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
- Runs on Ubuntu across Java 11, 17, 21, and 25 with `-Pdocker` enabled (plus an optional manual `workflow_dispatch` Windows Java 25 job without `-Pdocker`)
- Runs on push to `master`, `releases/2.0.x`, `releases/1.6.x`, and all PRs (ignoring `**/*.md` and `docs/**` changes)
- Uses Maven caching for faster builds
