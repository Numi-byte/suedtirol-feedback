package it.bz.sta.feedback.storage;

import it.bz.sta.feedback.config.AppProperties;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.net.URI;
import java.time.Duration;

/**
 * Amazon S3 storage. Credentials come from the default AWS provider chain
 * (ECS task role, EC2 instance profile, or AWS_* variables locally); a custom
 * endpoint can point at MinIO/LocalStack for development.
 */
@Component
public class S3PhotoStorage implements PhotoStorage {
    private final S3Client client;
    private final S3Presigner presigner;
    private final String bucket;
    private final String prefix;

    public S3PhotoStorage(AppProperties properties) {
        AppProperties.S3 s3 = properties.s3();
        Region region = Region.of(s3.region() == null || s3.region().isBlank() ? "eu-central-1" : s3.region());
        S3Configuration config = S3Configuration.builder().pathStyleAccessEnabled(s3.pathStyle()).build();
        var clientBuilder = S3Client.builder().region(region).serviceConfiguration(config);
        var presignerBuilder = S3Presigner.builder().region(region).serviceConfiguration(config);
        if (s3.endpoint() != null && !s3.endpoint().isBlank()) clientBuilder.endpointOverride(URI.create(s3.endpoint()));
        String presignEndpoint = s3.publicEndpoint() != null && !s3.publicEndpoint().isBlank() ? s3.publicEndpoint() : s3.endpoint();
        if (presignEndpoint != null && !presignEndpoint.isBlank()) presignerBuilder.endpointOverride(URI.create(presignEndpoint));
        this.client = clientBuilder.build();
        this.presigner = presignerBuilder.build();
        this.bucket = s3.bucket();
        String p = s3.keyPrefix() == null ? "" : s3.keyPrefix().replaceAll("^/+", "");
        this.prefix = p.isEmpty() || p.endsWith("/") ? p : p + "/";
    }

    private String key(String path) {
        return prefix + path;
    }

    @Override
    public void put(String path, byte[] content, String contentType) {
        client.putObject(PutObjectRequest.builder().bucket(bucket).key(key(path)).contentType(contentType)
                .serverSideEncryption(ServerSideEncryption.AES256).build(), RequestBody.fromBytes(content));
    }

    @Override
    public void delete(String path) {
        client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key(path)).build());
    }

    @Override
    public String presignedGetUrl(String path, Duration ttl) {
        return presigner.presignGetObject(GetObjectPresignRequest.builder().signatureDuration(ttl)
                .getObjectRequest(GetObjectRequest.builder().bucket(bucket).key(key(path)).build()).build()).url().toString();
    }

    @PreDestroy
    void close() {
        client.close();
        presigner.close();
    }
}
