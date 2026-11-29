package che.glucosemonitorbe.storage;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Round trip against a real MinIO (same image as docker-compose.yml): upload stores the object
 * under the server-built key in the configured bucket with path-style addressing, download serves
 * the same bytes and content type back, delete removes it.
 */
@Testcontainers
class NotePhotoStorageServiceMinioTest {

    private static final String BUCKET = "note-photos-test";
    // Throwaway credentials for a container that lives only for this test.
    private static final String USER = "test-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String PASSWORD = UUID.randomUUID().toString();

    @Container
    static final GenericContainer<?> MINIO = new GenericContainer<>("pgsty/minio:RELEASE.2026-08-04T00-00-00Z")
            .withCommand("server", "/data")
            .withEnv("MINIO_ROOT_USER", USER)
            .withEnv("MINIO_ROOT_PASSWORD", PASSWORD)
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));

    private static S3StorageProperties properties;

    @BeforeAll
    static void createBucket() {
        properties = new S3StorageProperties();
        properties.setEndpoint("http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        properties.setBucket(BUCKET);
        properties.setAccessKeyId(USER);
        properties.setSecretAccessKey(PASSWORD);
        try (S3Client admin = rawClient()) {
            admin.createBucket(b -> b.bucket(BUCKET));
        }
    }

    private static S3Client rawClient() {
        return S3Client.builder()
                .endpointOverride(URI.create(properties.getEndpoint()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(USER, PASSWORD)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }

    @Test
    void uploadThenDownloadReturnsTheSameBytesAndContentType() {
        NotePhotoStorageService service = new NotePhotoStorageService(properties);
        UUID userId = UUID.randomUUID();
        UUID noteId = UUID.randomUUID();
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3, 4};

        String key = service.upload(userId, noteId, new MockMultipartFile("photo", "../../evil.jpg", "image/jpeg", jpeg));

        assertTrue(key.matches("notes/" + userId + "/" + noteId + "/[0-9a-f-]{36}\\.jpg"),
                "key is built server-side, the client filename is ignored: " + key);
        try (S3Client admin = rawClient()) {
            assertEquals(jpeg.length, admin.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(key).build())
                    .contentLength());
        }
        NotePhotoStorageService.PhotoObject photo = service.download(key);
        assertArrayEquals(jpeg, photo.data());
        assertEquals("image/jpeg", photo.contentType());
    }

    @Test
    void downloadOfMissingObjectReturnsNull() {
        NotePhotoStorageService service = new NotePhotoStorageService(properties);

        assertNull(service.download("notes/" + UUID.randomUUID() + "/gone.jpg"));
    }

    @Test
    void deleteRemovesTheObject() {
        NotePhotoStorageService service = new NotePhotoStorageService(properties);
        String key = service.upload(UUID.randomUUID(), UUID.randomUUID(),
                new MockMultipartFile("photo", "meal.png", "image/png", new byte[]{9, 8, 7}));

        service.delete(key);

        assertNull(service.download(key));
        try (S3Client admin = rawClient()) {
            assertThrows(NoSuchKeyException.class,
                    () -> admin.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(key).build()));
        }
    }
}
