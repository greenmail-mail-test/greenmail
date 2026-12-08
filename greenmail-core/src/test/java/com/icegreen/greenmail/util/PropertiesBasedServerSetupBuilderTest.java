package com.icegreen.greenmail.util;

import org.junit.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


public class PropertiesBasedServerSetupBuilderTest {
    @Test
    public void testStartTlsEnabledByDefault() {
        ServerSetup setup = new ServerSetup(1, "localhost", ServerSetup.PROTOCOL_SMTP);

        assertThat(setup.isStartTlsEnabled()).isTrue();
    }

    @Test
    public void testStartTlsEnabled() {
        Properties properties = new Properties();
        properties.setProperty("greenmail.setup.test.smtp", "");
        properties.setProperty("greenmail.setup.test.imap", "");
        properties.setProperty("greenmail.setup.test.pop3", "");
        PropertiesBasedServerSetupBuilder setupBuilder = new PropertiesBasedServerSetupBuilder();

        ServerSetup[] setups = setupBuilder.build(properties);
        assertThat(setups)
            .hasSize(3)
            .extracting(ServerSetup::isStartTlsEnabled).allMatch(s->Boolean.TRUE);

        properties.setProperty(PropertiesBasedServerSetupBuilder.GREENMAIL_SETUP_STARTTLS_ENABLED, "");
        setups = setupBuilder.build(properties);
        assertThat(setups)
            .hasSize(3)
            .extracting(ServerSetup::isStartTlsEnabled).allMatch(s->Boolean.TRUE);

        properties.setProperty(PropertiesBasedServerSetupBuilder.GREENMAIL_SETUP_STARTTLS_ENABLED, "false");
        setups = setupBuilder.build(properties);
        assertThat(setups)
            .hasSize(3)
            .allMatch(s-> !s.isStartTlsEnabled());
    }

    @Test
    public void testMaxDataSize() {
        Properties properties = new Properties();
        properties.setProperty("greenmail.setup.test.smtp", "");
        PropertiesBasedServerSetupBuilder setupBuilder = new PropertiesBasedServerSetupBuilder();

        ServerSetup[] setups = setupBuilder.build(properties);
        assertThat(setups).hasSize(1);
        assertThat(setups[0].getMaxDataSize()).isEqualTo(ServerSetup.DEFAULT_MAX_DATA_SIZE);

        properties.setProperty(PropertiesBasedServerSetupBuilder.GREENMAIL_SETUP_MAX_DATA_SIZE, "1024");
        setups = setupBuilder.build(properties);
        assertThat(setups).hasSize(1);
        assertThat(setups[0].getMaxDataSize()).isEqualTo(1024);
        assertThat(setups[0]).isEqualTo(ServerSetupTest.SMTP.maxDataSize(1024));

        assertThatThrownBy(() -> ServerSetupTest.SMTP.maxDataSize(-1))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testCreate() {
        Properties properties = new Properties();

        properties.setProperty("greenmail.setup.all", "");
        final PropertiesBasedServerSetupBuilder setupBuilder = new PropertiesBasedServerSetupBuilder();
        ServerSetup[] setups = setupBuilder.build(properties);
        assertThat(setups).isEqualTo(ServerSetup.ALL);

        properties.clear();
        properties.setProperty("greenmail.setup.imap", "");
        setups = setupBuilder.build(properties);
        assertThat(setups).isEqualTo(new ServerSetup[]{ServerSetup.IMAP});

        properties.clear();
        properties.setProperty("greenmail.setup.test.all", "");
        setups = setupBuilder.build(properties);
        assertThat(setups).isEqualTo(ServerSetupTest.ALL);

        properties.clear();
        properties.setProperty("greenmail.setup.test.smtp", "");
        setups = setupBuilder.build(properties);
        assertThat(setups).isEqualTo(new ServerSetup[]{ServerSetupTest.SMTP});

        // With debug
        properties.clear();
        properties.setProperty("greenmail.setup.test.smtp", "");
        properties.setProperty(PropertiesBasedServerSetupBuilder.GREENMAIL_VERBOSE, "");
        setups = setupBuilder.build(properties);
        assertThat(setups[0].isVerbose()).isTrue();
        assertThat(setups).isEqualTo(new ServerSetup[]{ServerSetupTest.SMTP.verbose(true)});

        // With hostname
        properties.clear();
        properties.setProperty("greenmail.setup.test.smtp", "");
        properties.setProperty("greenmail.hostname", "0.0.0.0");
        setups = setupBuilder.build(properties);
        assertThat(setups).isEqualTo(new ServerSetup[]{ServerSetupTest.SMTP.createCopy("0.0.0.0")});
        assertThat(setups[0].isVerbose()).isFalse();


        // Default test setups
        for (ServerSetup setup : ServerSetupTest.ALL) {
            properties.clear();
            properties.setProperty("greenmail." + setup.getProtocol() + ".hostname", "127.0.0.1");
            properties.setProperty("greenmail." + setup.getProtocol() + ".port", Integer.toString(setup.getPort()));
            setups = setupBuilder.build(properties);
            assertThat(setups).isEqualTo(new ServerSetup[]{setup});
        }

        // Specific setup
        properties.clear();
        properties.setProperty("greenmail.smtp.hostname", "127.0.0.1");
        properties.setProperty("greenmail.smtp.port", "3025");
        properties.setProperty("greenmail.imap.hostname", "127.0.0.1");
        properties.setProperty("greenmail.imap.port", "3143");
        setups = setupBuilder.build(properties);
        assertThat(setups).isEqualTo(ServerSetupTest.SMTP_IMAP);
    }
}
