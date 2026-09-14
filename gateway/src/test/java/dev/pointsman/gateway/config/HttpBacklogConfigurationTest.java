package dev.pointsman.gateway.config;

import org.apache.coyote.ProtocolHandler;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.http11.Http11NioProtocol;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.autoconfigure.web.embedded.TomcatWebServerFactoryCustomizer;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.web.embedded.tomcat.TomcatProtocolHandlerCustomizer;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class HttpBacklogConfigurationTest {
    @Test
    void shippedBacklogReachesTheConnectorBeforeApplicationAdmission() throws Exception {
        assertThat(protocol(Map.of()).getAcceptCount()).isEqualTo(1024);
    }

    @Test
    void standardEnvironmentOverrideReachesTheActualProtocolHandler() throws Exception {
        assertThat(protocol(Map.of("SERVER_TOMCAT_ACCEPTCOUNT", "257")).getAcceptCount()).isEqualTo(257);
    }

    @SuppressWarnings("unchecked")
    private Http11NioProtocol protocol(Map<String, Object> environment) throws Exception {
        var env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment));
        for (var source : new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))) {
            env.getPropertySources().addLast(source);
        }
        ServerProperties properties = Binder.get(env).bind("server", ServerProperties.class).get();
        var factory = new TomcatServletWebServerFactory();
        new TomcatWebServerFactoryCustomizer(env, properties).customize(factory);
        var connector = new Connector();
        for (var customizer : factory.getTomcatConnectorCustomizers()) {
            customizer.customize(connector);
        }
        var protocol = (Http11NioProtocol) connector.getProtocolHandler();
        for (var customizer : factory.getTomcatProtocolHandlerCustomizers()) {
            ((TomcatProtocolHandlerCustomizer<ProtocolHandler>) customizer).customize(protocol);
        }
        return protocol;
    }
}
