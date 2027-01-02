package link.sharedworld.sync;

import link.sharedworld.api.SharedWorldModels.ManifestFileDto;

import java.nio.file.Path;

public record PreparedWorldFile(
        Path sourcePath,
        String relativePath,
        String hash,
        long size,
        long compressedSize,
        String contentType,
        boolean deltaCapable,
        byte[] overrideBytes
) {}
