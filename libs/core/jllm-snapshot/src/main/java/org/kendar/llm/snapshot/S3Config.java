package org.kendar.llm.snapshot;

import java.time.Duration;

/**
 * Where an {@link S3SnapshotStore} keeps its objects.
 *
 * @param endpoint        {@code https://s3.eu-west-1.amazonaws.com}, {@code http://minio:9000}, an R2 or Wasabi URL
 * @param region          signing region ({@code us-east-1} when blank; R2: {@code auto})
 * @param bucket          the bucket
 * @param prefix          prepended to every object name ({@code ""} or ending with {@code /})
 * @param accessKey       access key id
 * @param secretKey       secret access key
 * @param sessionToken    temporary credentials' token; null when none
 * @param pathStyle       {@code <endpoint>/<bucket>/key} (MinIO, most compatibles) rather than {@code <bucket>.<host>}
 * @param timeout         connect timeout
 * @param transferTimeout timeout of one request, transfer included
 */
public record S3Config(String endpoint, String region, String bucket, String prefix, String accessKey, String secretKey,
                       String sessionToken, boolean pathStyle, Duration timeout, Duration transferTimeout) {

    public S3Config {
        if (endpoint == null || endpoint.isBlank()) throw new IllegalArgumentException("S3 endpoint missing");
        if (bucket == null || bucket.isBlank()) throw new IllegalArgumentException("S3 bucket missing");
        if (accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()) {
            throw new IllegalArgumentException("S3 access key and secret key are required");
        }
        endpoint = endpoint.strip().replaceAll("/+$", "");
        region = region == null || region.isBlank() ? "us-east-1" : region.strip();
        prefix = prefix == null ? "" : prefix.strip();
        if (!prefix.isEmpty() && !prefix.endsWith("/")) prefix = prefix + "/";
        timeout = timeout == null ? Duration.ofSeconds(10) : timeout;
        transferTimeout = transferTimeout == null ? Duration.ofMinutes(10) : transferTimeout;
    }

    @Override
    public String toString() { // never the secrets
        return "S3Config[" + endpoint + ", " + region + ", " + bucket + ", prefix=" + prefix + ", pathStyle=" + pathStyle + "]";
    }
}
