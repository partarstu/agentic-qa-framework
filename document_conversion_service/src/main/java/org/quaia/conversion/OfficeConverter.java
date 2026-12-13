// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import com.google.common.io.MoreFiles;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.clients.conversion.OfficeFormat;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import static com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE;
import static java.lang.ProcessBuilder.Redirect.DISCARD;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.quaia.core.utils.CommonUtils.cancellationOf;

/**
 * Converts office documents with a headless LibreOffice process, isolated per conversion in a fresh profile that loads no linked
 * content, and bounded in time and concurrency.
 */
@Singleton
final class OfficeConverter {
    private static final Logger LOG = LoggerFactory.getLogger(OfficeConverter.class);
    private static final String SOFFICE = "soffice";
    // The name of the source file is fixed, so that nothing of the caller's file name reaches the file system or the command line.
    private static final String SOURCE_STEM = "document";
    private static final String PDF = "pdf";
    private static final String XLSX = "xlsx";
    private static final long KILL_GRACE_SECONDS = 5;
    // An uploaded document may carry macros and link images, other documents or URLs, which LibreOffice would run or load while converting
    // it: macros never run, links are never updated, content linked from an untrusted location (every conversion's directory) is blocked,
    // and every HTTP(S) request goes to a proxy on the discard port, where no connection can be made.
    private static final String HARDENED_PROFILE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <oor:items xmlns:oor="http://openoffice.org/2001/registry" xmlns:xs="http://www.w3.org/2001/XMLSchema" \
            xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
              <item oor:path="/org.openoffice.Office.Common/Security/Scripting">\
            <prop oor:name="BlockUntrustedRefererLinks" oor:op="fuse"><value>true</value></prop></item>
              <item oor:path="/org.openoffice.Office.Common/Security/Scripting">\
            <prop oor:name="DisableMacrosExecution" oor:op="fuse"><value>true</value></prop></item>
              <item oor:path="/org.openoffice.Office.Common/Security/Scripting">\
            <prop oor:name="MacroSecurityLevel" oor:op="fuse"><value>3</value></prop></item>
              <item oor:path="/org.openoffice.Office.Writer/Content/Update">\
            <prop oor:name="Link" oor:op="fuse"><value>2</value></prop></item>
              <item oor:path="/org.openoffice.Office.Calc/Content/Update"><prop oor:name="Link" oor:op="fuse"><value>1</value></prop></item>
              <item oor:path="/org.openoffice.Inet/Settings"><prop oor:name="ooInetProxyType" oor:op="fuse"><value>1</value></prop></item>
              <item oor:path="/org.openoffice.Inet/Settings">\
            <prop oor:name="ooInetHTTPProxyName" oor:op="fuse"><value>127.0.0.1</value></prop></item>
              <item oor:path="/org.openoffice.Inet/Settings">\
            <prop oor:name="ooInetHTTPProxyPort" oor:op="fuse"><value>9</value></prop></item>
              <item oor:path="/org.openoffice.Inet/Settings">\
            <prop oor:name="ooInetHTTPSProxyName" oor:op="fuse"><value>127.0.0.1</value></prop></item>
              <item oor:path="/org.openoffice.Inet/Settings">\
            <prop oor:name="ooInetHTTPSProxyPort" oor:op="fuse"><value>9</value></prop></item>
              <item oor:path="/org.openoffice.Inet/Settings"><prop oor:name="ooInetNoProxy" oor:op="fuse"><value></value></prop></item>
            </oor:items>
            """;

    private final Duration timeout;
    private final Semaphore conversionSlots;
    private final Supplier<Optional<Path>> sofficeLocator;
    private final ProcessStarter processStarter;

    /** Starts the conversion process; a seam for the operating system. */
    @FunctionalInterface
    interface ProcessStarter {
        @NotNull Process start(@NotNull ProcessBuilder builder) throws IOException;
    }

    @Inject
    OfficeConverter(@NotNull DocumentConversionConfig config) {
        this(config, () -> findOnPath(SOFFICE), ProcessBuilder::start);
    }

    OfficeConverter(@NotNull DocumentConversionConfig config, @NotNull Supplier<Optional<Path>> sofficeLocator,
                    @NotNull ProcessStarter processStarter) {
        this.timeout = config.getTimeout();
        this.conversionSlots = new Semaphore(config.getConcurrency(), true);
        this.sofficeLocator = sofficeLocator;
        this.processStarter = processStarter;
    }

    /** Whether LibreOffice is installed; logs why not. */
    boolean isAvailable() {
        if (sofficeLocator.get().isEmpty()) {
            LOG.error("The LibreOffice binary (soffice) is missing; no office document can be converted.");
            return false;
        }
        return true;
    }

    /**
     * Converts an office document to PDF.
     *
     * @throws ConversionFailedException when the document cannot be converted
     * @throws ConverterBusyException    when no conversion slot frees within the conversion timeout
     * @throws UncheckedIOException      when the files of the conversion cannot be written or its process not started
     */
    byte @NotNull [] toPdf(byte @NotNull [] content, @NotNull String fileName) {
        return convert(content, fileName, PDF);
    }

    /** Converts a workbook to XLSX, failing as {@link #toPdf} does. */
    byte @NotNull [] toXlsx(byte @NotNull [] content, @NotNull String fileName) {
        return convert(content, fileName, XLSX);
    }

    private byte[] convert(byte[] content, String fileName, String targetFormat) {
        var sourceName = SOURCE_STEM + OfficeFormat.extensionOf(fileName);
        acquireSlot(conversionSlots, timeout, fileName);
        try (var work = TemporaryDirectory.create("convert-")) {
            var source = Files.write(work.path().resolve(sourceName), content);
            var outputDirectory = Files.createDirectory(work.path().resolve("out"));
            return Files.readAllBytes(runSoffice(source, outputDirectory, targetFormat, work.path(), fileName));
        } catch (IOException e) {
            // A failure of the file system or of the process start is no failed conversion of the document.
            throw new UncheckedIOException("Converting '%s' failed: %s".formatted(fileName, e.getMessage()), e);
        } finally {
            conversionSlots.release();
        }
    }

    /** Takes one of the slots, waiting at most the timeout, or throws {@link ConverterBusyException}. */
    static void acquireSlot(@NotNull Semaphore slots, @NotNull Duration timeout, @NotNull String fileName) {
        try {
            if (!slots.tryAcquire(timeout.toSeconds(), SECONDS)) {
                throw new ConverterBusyException("No conversion slot freed within %d seconds for '%s'.".formatted(timeout.toSeconds(),
                        fileName));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf("Converting '%s' was interrupted".formatted(fileName), e);
        }
    }

    private Path runSoffice(Path source, Path outputDirectory, String targetFormat, Path workDirectory, String fileName)
            throws IOException {
        var soffice = sofficeLocator.get().orElseThrow(() -> new ConversionFailedException("The LibreOffice binary (soffice) is missing."));
        var errorOutput = workDirectory.resolve("soffice-stderr.txt");
        try (var profile = TemporaryDirectory.create("lo-profile-")) {
            Files.writeString(Files.createDirectory(profile.path().resolve("user")).resolve("registrymodifications.xcu"), HARDENED_PROFILE);
            var command = List.of(soffice.toString(), "--headless", "--nologo", "--nodefault", "--norestore", "--nofirststartwizard",
                    "-env:UserInstallation=%s".formatted(profile.path().toUri()), "--convert-to", targetFormat, "--outdir",
                    outputDirectory.toString(), source.toString());
            var process = processStarter.start(new ProcessBuilder(command).redirectOutput(DISCARD).redirectError(errorOutput.toFile()));
            awaitExit(process, fileName);
            if (process.exitValue() != 0) {
                var errors = Files.exists(errorOutput) ? Files.readString(errorOutput).strip() : "";
                throw new ConversionFailedException("soffice exited with %d: %s".formatted(process.exitValue(), errors));
            }
        }
        var produced = outputDirectory.resolve("%s.%s".formatted(SOURCE_STEM, targetFormat));
        if (!Files.exists(produced)) {
            var message = "soffice produced no %s for '%s'.".formatted(targetFormat.toUpperCase(Locale.ROOT), fileName);
            throw new ConversionFailedException(message);
        }
        return produced;
    }

    private void awaitExit(Process process, String fileName) {
        try {
            if (!process.waitFor(timeout.toSeconds(), SECONDS)) {
                kill(process);
                throw new ConversionFailedException("Converting '%s' timed out after %d seconds.".formatted(fileName, timeout.toSeconds()));
            }
        } catch (InterruptedException e) {
            kill(process);
            Thread.currentThread().interrupt();
            throw cancellationOf("Converting '%s' was interrupted".formatted(fileName), e);
        }
    }

    private static void kill(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(KILL_GRACE_SECONDS, SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static Optional<Path> findOnPath(String executable) {
        var searchPath = Optional.ofNullable(System.getenv("PATH")).orElse("");
        var suffixes = File.separatorChar == '\\' ? windowsExecutableSuffixes() : List.of("");
        return Arrays.stream(searchPath.split(File.pathSeparator))
                .filter(directory -> !directory.isBlank())
                .flatMap(directory -> suffixes.stream().flatMap(suffix -> candidate(directory, executable, suffix).stream()))
                .filter(candidate -> Files.isRegularFile(candidate) && Files.isExecutable(candidate))
                .findFirst();
    }

    private static List<String> windowsExecutableSuffixes() {
        var suffixes = Optional.ofNullable(System.getenv("PATHEXT")).orElse(".EXE");
        return Arrays.stream(suffixes.split(";")).map(suffix -> suffix.toLowerCase(Locale.ROOT)).toList();
    }

    private static Optional<Path> candidate(String directory, String executable, String suffix) {
        try {
            return Optional.of(Path.of(directory, "%s%s".formatted(executable, suffix)));
        } catch (InvalidPathException _) {
            // A malformed entry of the search path names no executable; the other entries are still searched.
            return Optional.empty();
        }
    }

    /** A temporary directory that is deleted with everything in it when closed. */
    record TemporaryDirectory(@NotNull Path path) implements AutoCloseable {

        static @NotNull TemporaryDirectory create(@NotNull String prefix) throws IOException {
            return new TemporaryDirectory(Files.createTempDirectory(prefix));
        }

        @Override
        public void close() throws IOException {
            MoreFiles.deleteRecursively(path, ALLOW_INSECURE);
        }
    }

    /** A document that could not be converted: an unreadable or unsafe file, or a failed or timed-out LibreOffice run. */
    static final class ConversionFailedException extends RuntimeException {

        ConversionFailedException(@NotNull String message) {
            super(message);
        }

        ConversionFailedException(@NotNull String message, @NotNull Throwable cause) {
            super(message, cause);
        }
    }

    /** A conversion that found every conversion slot taken for longer than the conversion timeout. */
    static final class ConverterBusyException extends RuntimeException {

        ConverterBusyException(@NotNull String message) {
            super(message);
        }
    }
}
