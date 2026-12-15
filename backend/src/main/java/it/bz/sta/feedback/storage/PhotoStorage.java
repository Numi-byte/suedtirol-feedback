package it.bz.sta.feedback.storage;

import java.time.Duration;

/** Private storage for feedback photos (Amazon S3 in production). */
public interface PhotoStorage {
    void put(String path, byte[] content, String contentType);
    void delete(String path);
    String presignedGetUrl(String path, Duration ttl);
}
