package com.kidsnote.backup.channel;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;

import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link SftpOutboxHandler}: atomic copy-then-move delivery
 * (staging original preserved, no {@code .tmp_} residue), path traversal
 * defense on the configured directory and the file name (H-3), and
 * symbolic-link escape blocking (P0-4).
 */
class SftpOutboxHandlerTest {

    @TempDir
    Path tempDir;

    private Path stagingDir;
    private Path outboxDir;
    private SftpOutboxHandler handler;
    private DeliveryTarget target;

    @BeforeEach
    void setUp() throws IOException {
        stagingDir = tempDir.resolve("staging");
        outboxDir = tempDir.resolve("outbox");
        Files.createDirectories(stagingDir);
        Files.createDirectories(outboxDir);
        BackupProperties properties = new BackupProperties();
        properties.setOutboxBaseDir(outboxDir);
        handler = new SftpOutboxHandler(properties, new ObjectMapper());
        target = new DeliveryTarget(1, 1, "pixel1", ChannelType.SFTP_OUTBOX, "v1:enc", TargetStatus.ACTIVE, null);
    }

    private CollectedPhoto photo(String fileName, Path stagingFile) {
        return new CollectedPhoto(1, 1, "r1", "img1", Instant.parse("2026-05-20T06:30:00Z"),
                fileName, stagingFile.toAbsolutePath().toString(), null);
    }

    private Path writeStaging(String name, byte[] content) throws IOException {
        Path file = stagingDir.resolve(name);
        Files.write(file, content);
        return file;
    }

    @Test
    void copiesStagingFileToOutboxAtomicallyAndKeepsStagingOriginal() throws IOException {
        byte[] content = "photo-bytes-123".getBytes(StandardCharsets.UTF_8);
        Path stagingFile = writeStaging("img1.jpg", content);

        handler.deliver(target, "{\"subDir\":\"pixel1\"}", photo("photo1.jpg", stagingFile), stagingFile);

        Path delivered = outboxDir.resolve("pixel1").resolve("photo1.jpg");
        assertTrue(Files.isRegularFile(delivered), "outbox file must exist");
        assertArrayEquals(content, Files.readAllBytes(delivered));
        assertTrue(Files.isRegularFile(stagingFile), "staging original must be preserved (copy, not move)");
        assertArrayEquals(content, Files.readAllBytes(stagingFile));
        try (Stream<Path> entries = Files.list(outboxDir.resolve("pixel1"))) {
            assertTrue(entries.noneMatch(p -> p.getFileName().toString().startsWith(".tmp_")),
                    "no .tmp_ residue may remain");
        }
    }

    @Test
    void outboxDirConfigFieldIsAlsoSupported() throws IOException {
        Path stagingFile = writeStaging("img1.jpg", "x".getBytes(StandardCharsets.UTF_8));
        handler.deliver(target, "{\"outboxDir\":\"pixel1\"}", photo("photo1.jpg", stagingFile), stagingFile);
        assertTrue(Files.isRegularFile(outboxDir.resolve("pixel1").resolve("photo1.jpg")));
    }

    @Test
    void absoluteOutboxDirInsideBaseIsAllowed() throws IOException {
        Path stagingFile = writeStaging("img1.jpg", "x".getBytes(StandardCharsets.UTF_8));
        Path deep = outboxDir.resolve("deep");
        handler.deliver(target, "{\"outboxDir\":\"" + deep.toAbsolutePath() + "\"}",
                photo("photo1.jpg", stagingFile), stagingFile);
        assertTrue(Files.isRegularFile(deep.resolve("photo1.jpg")));
    }

    @Test
    void pathTraversalInFileNameIsRejected() throws IOException {
        Path stagingFile = writeStaging("img1.jpg", "x".getBytes(StandardCharsets.UTF_8));
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> handler.deliver(target, "{\"subDir\":\"pixel1\"}", photo("../evil.jpg", stagingFile), stagingFile));
        assertFalse(Files.exists(outboxDir.resolve("evil.jpg")), "nothing may be written outside the outbox dir");
        assertFalse(Files.exists(outboxDir.getParent().resolve("evil.jpg")));
        assertTrue(Files.isRegularFile(stagingFile), "staging original untouched");
        assertFalse(e.getMessage().contains("../evil.jpg"));
    }

    @Test
    void pathTraversalInOutboxDirIsRejected() throws IOException {
        Path stagingFile = writeStaging("img1.jpg", "x".getBytes(StandardCharsets.UTF_8));

        assertThrows(DeliveryException.class, () -> handler.deliver(target,
                "{\"outboxDir\":\"../escape\"}", photo("photo1.jpg", stagingFile), stagingFile));
        assertFalse(Files.exists(tempDir.resolve("escape")), "must not create directories outside the base");

        // absolute path outside the base is rejected as well
        assertThrows(DeliveryException.class, () -> handler.deliver(target,
                "{\"outboxDir\":\"" + tempDir.toAbsolutePath() + "\"}", photo("photo1.jpg", stagingFile), stagingFile));
        assertFalse(Files.exists(tempDir.resolve("photo1.jpg")), "must not write outside the outbox base");
    }

    @Test
    void p0_4_edgeFileNamesAreRejected() throws IOException {
        Path stagingFile = writeStaging("img1.jpg", "x".getBytes(StandardCharsets.UTF_8));
        for (String bad : new String[] {".", "..", "evil\0.jpg", "evil\n.jpg", "evil\t.jpg",
                "a/b.jpg", "a\\b.jpg", "..\\evil.jpg", "x".repeat(201)}) {
            DeliveryException e = assertThrows(DeliveryException.class,
                    () -> handler.deliver(target, "{\"subDir\":\"pixel1\"}", photo(bad, stagingFile), stagingFile),
                    "fileName must be rejected: " + bad.replace('\0', '?').replace('\n', '?'));
            assertFalse(e.getMessage().contains(bad), "rejected file name must not be echoed");
        }
        assertTrue(Files.isRegularFile(stagingFile));
    }

    @Test
    void p0_4_symbolicLinkDirectoryEscapeIsBlocked() throws IOException {
        Path stagingFile = writeStaging("img1.jpg", "x".getBytes(StandardCharsets.UTF_8));
        // outbox/pixel1 is a symlink pointing OUTSIDE the outbox base
        Path outside = tempDir.resolve("outside");
        Files.createDirectories(outside);
        Files.createSymbolicLink(outboxDir.resolve("pixel1"), outside);

        assertThrows(DeliveryException.class, () -> handler.deliver(target,
                "{\"subDir\":\"pixel1\"}", photo("photo1.jpg", stagingFile), stagingFile));
        assertFalse(Files.exists(outside.resolve("photo1.jpg")), "nothing may be written through the symlink");
        assertTrue(Files.isRegularFile(stagingFile));
    }

    @Test
    void p0_4_symbolicLinkDestinationFileIsBlocked() throws IOException {
        Path stagingFile = writeStaging("img1.jpg", "x".getBytes(StandardCharsets.UTF_8));
        Path sub = outboxDir.resolve("pixel1");
        Files.createDirectories(sub);
        Path outside = tempDir.resolve("outside-target.jpg");
        Files.write(outside, "outside".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(sub.resolve("photo1.jpg"), outside);

        assertThrows(DeliveryException.class, () -> handler.deliver(target,
                "{\"subDir\":\"pixel1\"}", photo("photo1.jpg", stagingFile), stagingFile));
        assertEquals("outside", Files.readString(outside), "the symlink target must not be overwritten");
    }

    @Test
    void unreadableConfigRaisesSafeExceptionWithoutEchoingContent() throws IOException {
        Path stagingFile = writeStaging("img1.jpg", "x".getBytes(StandardCharsets.UTF_8));
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> handler.deliver(target, "not-json-at-all", photo("photo1.jpg", stagingFile), stagingFile));
        assertFalse(e.getMessage().contains("not-json-at-all"));
    }
}
