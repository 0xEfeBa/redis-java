package com.redisjava.spring;

import com.redisjava.server.ServerConfig;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Starts an embedded J-Redis server and points Spring Data Redis at it.
 *
 * <p>Runs before Spring Boot's Redis auto-configuration (Spring Boot 3 and 4
 * class names) so the connection settings are in place when the client is
 * created. Turn it off with {@code redis-java.enabled=false}, for example to
 * use a real Redis in production.</p>
 */
@AutoConfiguration(beforeName = {
        // Spring Boot 3.x
        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        // Spring Boot 4.x
        "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration"
})
@ConditionalOnProperty(prefix = RedisJavaProperties.PREFIX, name = "enabled", havingValue = "true",
        matchIfMissing = true)
@EnableConfigurationProperties(RedisJavaProperties.class)
public class RedisJavaAutoConfiguration {

    /** Bean name of the server; Redis connection factories depend on it. */
    public static final String SERVER_BEAN = "redisJavaServer";

    private static final String CONNECTION_FACTORY =
            "org.springframework.data.redis.connection.RedisConnectionFactory";

    @Bean(name = SERVER_BEAN)
    @ConditionalOnMissingBean
    public RedisJavaServer redisJavaServer(RedisJavaProperties properties, Environment environment) {
        ServerConfig config = new ServerConfig();
        config.setPort(resolvePort(environment));
        config.setBindAddress(properties.getBind());
        config.setMaxMemory(properties.getMaxMemory().toBytes());
        config.setEvictionPolicy(properties.getEvictionPolicy());
        config.setIdleTimeoutMs(properties.getIdleTimeout().toMillis());
        config.setAofEnabled(properties.getAof().isEnabled());
        config.setAofPath(properties.getAof().getPath());
        config.setAofFsyncPolicy(properties.getAof().getFsync());
        config.setAofRewritePercentage(properties.getAof().getRewritePercentage());
        config.setAofRewriteMinSize(properties.getAof().getRewriteMinSize().toBytes());
        return new RedisJavaServer(config);
    }

    /**
     * Prepares the client settings before any bean is created, and makes Redis
     * connection factories start after (and stop before) the server.
     */
    @Bean
    public static BeanFactoryPostProcessor redisJavaClientSettings() {
        return new ClientSettings();
    }

    static int resolvePort(Environment env) {
        Integer port = env.getProperty(RedisJavaProperties.PREFIX + ".port", Integer.class);
        if (port == null) {
            port = env.getProperty("spring.data.redis.port", Integer.class, ServerConfig.DEFAULT_PORT);
        }
        return port;
    }

    private static final class ClientSettings implements BeanFactoryPostProcessor, EnvironmentAware {

        private ConfigurableEnvironment environment;

        @Override
        public void setEnvironment(Environment environment) {
            this.environment = (ConfigurableEnvironment) environment;
        }

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
            pointClientAtServer();
            startServerBeforeConnectionFactories(beanFactory);
        }

        private void pointClientAtServer() {
            Map<String, Object> settings = new HashMap<>();
            int port = resolvePort(environment);
            if (port == 0) {
                port = freePort();
                settings.put(RedisJavaProperties.PREFIX + ".port", port);
            }
            if (!environment.containsProperty("spring.data.redis.port")
                    || environment.getProperty(RedisJavaProperties.PREFIX + ".port") != null) {
                settings.put("spring.data.redis.port", port);
            }
            if (!environment.containsProperty("spring.data.redis.host")) {
                String bind = environment.getProperty(RedisJavaProperties.PREFIX + ".bind", "127.0.0.1");
                // "localhost" may resolve to ::1 while the server listens on IPv4
                settings.put("spring.data.redis.host", "0.0.0.0".equals(bind) ? "127.0.0.1" : bind);
            }
            if (!settings.isEmpty()) {
                environment.getPropertySources().addFirst(new MapPropertySource("redisJavaEmbedded", settings));
            }
        }

        private static int freePort() {
            try (ServerSocket socket = new ServerSocket(0)) {
                socket.setReuseAddress(true);
                return socket.getLocalPort();
            } catch (IOException e) {
                throw new UncheckedIOException("No free port for the embedded J-Redis server", e);
            }
        }

        private static void startServerBeforeConnectionFactories(ConfigurableListableBeanFactory beanFactory) {
            ClassLoader loader = beanFactory.getBeanClassLoader();
            if (!ClassUtils.isPresent(CONNECTION_FACTORY, loader)) {
                return;
            }
            Class<?> type = ClassUtils.resolveClassName(CONNECTION_FACTORY, loader);
            for (String name : beanFactory.getBeanNamesForType(type, true, false)) {
                BeanDefinition definition = beanFactory.getBeanDefinition(name);
                Set<String> dependsOn = new LinkedHashSet<>();
                if (definition.getDependsOn() != null) {
                    dependsOn.addAll(Arrays.asList(definition.getDependsOn()));
                }
                dependsOn.add(SERVER_BEAN);
                definition.setDependsOn(dependsOn.toArray(String[]::new));
            }
        }
    }
}
