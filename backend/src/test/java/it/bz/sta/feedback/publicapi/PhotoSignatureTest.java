package it.bz.sta.feedback.publicapi;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PhotoSignatureTest {
    @Test
    void detectsRealImageFormats() {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0};
        byte[] jpeg = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0};
        byte[] webp = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P', 0};
        assertThat(PhotoUploadController.matchesSignature("image/png", png)).isTrue();
        assertThat(PhotoUploadController.matchesSignature("image/jpeg", jpeg)).isTrue();
        assertThat(PhotoUploadController.matchesSignature("image/webp", webp)).isTrue();
        assertThat(PhotoUploadController.matchesSignature("image/jpeg", png)).isFalse();
        assertThat(PhotoUploadController.matchesSignature("image/png", "<svg/>".getBytes())).isFalse();
        assertThat(PhotoUploadController.matchesSignature("image/gif", png)).isFalse();
    }
}
