package com.powerbill;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.sql.DataSource;

import org.slf4j.MDC;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Counts the SQL statements one HTTP request executes. The integration context wraps its DataSource so every executed
 * statement is recorded against the request's correlation ID (the {@code X-Request-Id} header), but only while a test
 * is watching that ID. Test code only; production uses the plain connection pool.
 */
@TestConfiguration(proxyBeanMethods = false)
class StatementRecorder {
    private static final String CORRELATION_ID = "correlationId";
    private static final Map<String, Queue<String>> WATCHED = new ConcurrentHashMap<>();

    @Bean
    static BeanPostProcessor statementRecordingDataSource() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                return bean instanceof DataSource dataSource && !(bean instanceof RecordingDataSource)
                        ? new RecordingDataSource(dataSource) : bean;
            }
        };
    }

    /** Starts recording the statements of requests sent with this correlation ID. */
    static void watch(String correlationId) {
        WATCHED.put(correlationId, new ConcurrentLinkedQueue<>());
    }

    /** Stops recording and returns the statements executed for this correlation ID, in order. */
    static List<String> stop(String correlationId) {
        Queue<String> statements = WATCHED.remove(correlationId);
        return statements == null ? List.of() : List.copyOf(statements);
    }

    private static void record(String sql) {
        String correlationId = MDC.get(CORRELATION_ID);
        Queue<String> statements = correlationId == null ? null : WATCHED.get(correlationId);
        if (statements != null) {
            statements.add(sql);
        }
    }

    private static final class RecordingDataSource extends DelegatingDataSource {
        RecordingDataSource(DataSource target) {
            super(target);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return connection(super.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return connection(super.getConnection(username, password));
        }
    }

    /** Wraps a connection so the statements it creates record each execution. */
    private static Connection connection(Connection target) {
        return proxy(Connection.class, target, (proxy, method, args) -> {
            Object result = invoke(target, method, args);
            return switch (method.getName()) {
                case "prepareStatement", "prepareCall" -> statement(method.getReturnType(), result, (String) args[0]);
                case "createStatement" -> statement(method.getReturnType(), result, null);
                default -> result;
            };
        });
    }

    /** Records the prepared SQL, or the SQL passed to a plain statement's execute call, each time it runs. */
    private static Object statement(Class<?> type, Object target, String preparedSql) {
        return proxy(type, target, (proxy, method, args) -> {
            if (method.getName().startsWith("execute")) {
                record(args != null && args.length > 0 && args[0] instanceof String sql ? sql : preparedSql);
            }
            return invoke(target, method, args);
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Object target, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(StatementRecorder.class.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "Recording " + target;
                    default -> handler.invoke(proxy, method, args);
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
