package com.github.peacockxt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.peacockxt.configuration.RabbitMQDirectConfig;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.response.UploadPolicyResponse;
import io.minio.BucketExistsArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.StatObjectArgs;
import io.minio.messages.Item;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.AnonymousQueue;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

/**
 * Shared Testcontainers integration test base class spinning up the full PeacockXTR
 * production stack:
 * <ul>
 *   <li>MySQL 8.4 initialized and resettable from {@code classpath:seed/Database.sql}</li>
 *   <li>Redis ({@code redis:alpine}) for cache, idempotency keys, upload tickets, and WS tickets</li>
 *   <li>RabbitMQ ({@code rabbitmq:3.13-management-alpine}) for domain event backplane verification</li>
 *   <li>Silo / MinIO ({@code pgsty/silo:latest}) with {@code peacock-bucket-public} and {@code peacock-bucket-private}</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
public abstract class AbstractIntegrationTest {

    public static final String TEST_WEBHOOK_SECRET = "test-minio-webhook-secret";
    public static final String PUBLIC_BUCKET = "peacock-bucket-public";
    public static final String PRIVATE_BUCKET = "peacock-bucket-private";
    protected static final String MINIO_USER = "admin";
    protected static final String MINIO_PASS = "password123";

    protected static final MySQLContainer<?> MYSQL;
    protected static final GenericContainer<?> REDIS;
    protected static final RabbitMQContainer RABBITMQ;
    protected static final GenericContainer<?> MINIO;

    static {
        MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"))
                .withDatabaseName("peacockDb")
                .withUsername("testuser")
                .withPassword("testpass")
                .withCopyFileToContainer(
                        MountableFile.forClasspathResource("seed/Database.sql"),
                        "/docker-entrypoint-initdb.d/01-Database.sql")
                .withCopyFileToContainer(
                        MountableFile.forClasspathResource("seed/Database.sql"),
                        "/seed/Database.sql");

        REDIS = new GenericContainer<>(DockerImageName.parse("redis:alpine"))
                .withExposedPorts(6379);

        RABBITMQ = new RabbitMQContainer(DockerImageName.parse("rabbitmq:3.13-management-alpine"));

        MINIO = new GenericContainer<>(DockerImageName.parse("pgsty/silo:latest"))
                .withEnv("MINIO_ROOT_USER", MINIO_USER)
                .withEnv("MINIO_ROOT_PASSWORD", MINIO_PASS)
                .withCommand("server", "/data")
                .withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000));

        Startables.deepStart(MYSQL, REDIS, RABBITMQ, MINIO).join();

        initMinioBuckets();
    }

    private static void initMinioBuckets() {
        try {
            MinioClient client = MinioClient.builder()
                    .endpoint(getMinioEndpoint())
                    .region("us-east-1")
                    .credentials(MINIO_USER, MINIO_PASS)
                    .build();
            ensureBucket(client, PUBLIC_BUCKET);
            ensureBucket(client, PRIVATE_BUCKET);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize MinIO buckets in Testcontainer", e);
        }
    }

    private static void ensureBucket(MinioClient client, String bucket) throws Exception {
        boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
        if (!exists) {
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
        }
    }

    public static String getMinioEndpoint() {
        return "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000);
    }

    @DynamicPropertySource
    static void registerDynamicProperties(DynamicPropertyRegistry registry) {
        // MySQL
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");

        // Redis
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "");

        // RabbitMQ
        registry.add("spring.rabbitmq.host", RABBITMQ::getHost);
        registry.add("spring.rabbitmq.port", RABBITMQ::getAmqpPort);
        registry.add("spring.rabbitmq.username", RABBITMQ::getAdminUsername);
        registry.add("spring.rabbitmq.password", RABBITMQ::getAdminPassword);

        // MinIO
        registry.add("minio.endpoint", AbstractIntegrationTest::getMinioEndpoint);
        registry.add("minio.access-key", () -> MINIO_USER);
        registry.add("minio.secret-key", () -> MINIO_PASS);
        registry.add("minio.region", () -> "us-east-1");
        registry.add("minio.public-base-url", () -> "");
        registry.add("minio.webhook-secret", () -> TEST_WEBHOOK_SECRET);
        registry.add("minio.public.bucket-name", () -> PUBLIC_BUCKET);
        registry.add("minio.private.bucket-name", () -> PRIVATE_BUCKET);
    }

    @LocalServerPort
    protected int serverPort;

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected StringRedisTemplate stringRedisTemplate;

    @Autowired
    protected RedisConnectionFactory redisConnectionFactory;

    @Autowired
    protected MinioClient minioClient;

    @Autowired
    protected AmqpAdmin amqpAdmin;

    @Autowired
    protected RabbitTemplate rabbitTemplate;

    @Autowired
    protected DirectExchange directExchange;

    @BeforeEach
    void resetSeedDatabaseAndRedis() {
        resetDatabaseToSeed();
        flushRedis();
    }

    /**
     * Re-imports {@code /seed/Database.sql} inside the running MySQL 8.4 container so every test
     * method executes against a pristine, identical seed snapshot.
     */
    protected void resetDatabaseToSeed() {
        try {
            Container.ExecResult result = MYSQL.execInContainer(
                    "sh", "-c", "mysql -u root -p" + MYSQL.getPassword() + " peacockDb < /seed/Database.sql"
            );
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("Failed to reset MySQL seed DB: " + result.getStderr());
            }
        } catch (Exception e) {
            throw new IllegalStateException("Error resetting MySQL seed DB", e);
        }
    }

    /**
     * Flushes all keys from the Testcontainers Redis instance (caches, idempotency keys, tickets).
     */
    protected void flushRedis() {
        try (var conn = redisConnectionFactory.getConnection()) {
            conn.serverCommands().flushAll();
        }
    }

    /**
     * Generates a fresh random idempotency key header value.
     */
    protected String newIdempotencyKey() {
        return "ik-" + UUID.randomUUID();
    }

    /**
     * Declares a temporary RabbitMQ queue bound to {@link RabbitMQDirectConfig#DIRECT_EXCHANGE_NAME}
     * with {@code routingKey}, executes {@code action}, and waits up to 3 seconds for one
     * {@link InternalEvent}. Returns {@code null} if no message arrives.
     */
    protected InternalEvent<?> captureRabbitEvent(String routingKey, ThrowingRunnable action) throws Exception {
        Queue probeQueue = new AnonymousQueue();
        String queueName = amqpAdmin.declareQueue(probeQueue);
        Binding binding = BindingBuilder.bind(probeQueue).to(directExchange).with(routingKey);
        amqpAdmin.declareBinding(binding);
        try {
            action.run();
            Object raw = rabbitTemplate.receiveAndConvert(queueName, 3000L);
            return (InternalEvent<?>) raw;
        } finally {
            amqpAdmin.removeBinding(binding);
            amqpAdmin.deleteQueue(queueName);
        }
    }

    /**
     * Checks whether an object currently exists in the given MinIO bucket.
     */
    protected boolean minioObjectExists(String bucket, String objectKey) {
        try {
            minioClient.statObject(StatObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Uploads raw bytes directly into MinIO for test fixture setup.
     */
    protected void putMinioObject(String bucket, String objectKey, byte[] data, String contentType) throws Exception {
        minioClient.putObject(PutObjectArgs.builder()
                .bucket(bucket)
                .object(objectKey)
                .stream(new ByteArrayInputStream(data), data.length, -1)
                .contentType(contentType)
                .build());
    }

    /**
     * Convenience overload uploading UTF-8 text into MinIO.
     */
    protected void putMinioTextObject(String bucket, String objectKey, String text, String contentType) throws Exception {
        putMinioObject(bucket, objectKey, text.getBytes(StandardCharsets.UTF_8), contentType);
    }

    /**
     * Removes all objects from a MinIO bucket to isolate storage tests cleanly.
     */
    protected void clearMinioBucket(String bucket) throws Exception {
        Iterable<Result<Item>> items = minioClient.listObjects(
                ListObjectsArgs.builder().bucket(bucket).recursive(true).build());
        for (Result<Item> r : items) {
            Item item = r.get();
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(bucket)
                    .object(item.objectName())
                    .build());
        }
    }

    /**
     * Executes a genuine S3 Presigned POST {@code multipart/form-data} upload directly against the
     * Testcontainers MinIO/Silo server using the {@link UploadPolicyResponse} returned by {@code upload-policy}.
     * <p>
     * All entries in {@code policyResponse.fields()} are forwarded verbatim without stripping any keys,
     * matching standard S3 browser/client {@code FormData} submission to {@code policyResponse.uploadUrl()}.
     *
     * @param policyResponse      response returned by {@code /upload-policy} ({@code uploadUrl} + signed {@code fields})
     * @param fileBytes           payload bytes for the {@code file} part
     * @param fileName            filename attribute on the {@code file} part
     * @param overrideContentType optional override for {@code Content-Type} form field (null keeps policy value)
     */
    protected HttpResponse<String> postMultipartToMinio(
            UploadPolicyResponse policyResponse,
            byte[] fileBytes,
            String fileName,
            String overrideContentType
    ) throws Exception {
        String boundary = "----PeacockTestBoundary" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] crlf = "\r\n".getBytes(StandardCharsets.UTF_8);

        Map<String, String> fields = policyResponse.fields();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            String key = entry.getKey();
            String value = ("Content-Type".equals(key) && overrideContentType != null)
                    ? overrideContentType
                    : entry.getValue();
            baos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            baos.write(("Content-Disposition: form-data; name=\"" + key + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            baos.write(value.getBytes(StandardCharsets.UTF_8));
            baos.write(crlf);
        }

        String partContentType = overrideContentType != null
                ? overrideContentType
                : fields.getOrDefault("Content-Type", "application/octet-stream");
        baos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        baos.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        baos.write(("Content-Type: " + partContentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        baos.write(fileBytes);
        baos.write(crlf);
        baos.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        URI targetUri = URI.create(getMinioEndpoint() + policyResponse.uploadUrl());
        HttpRequest request = HttpRequest.newBuilder(targetUri)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray()))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @FunctionalInterface
    protected interface ThrowingRunnable {
        void run() throws Exception;
    }
}
