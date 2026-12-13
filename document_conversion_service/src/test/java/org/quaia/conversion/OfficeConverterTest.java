// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.conversion.OfficeConverter.ConversionFailedException;
import org.quaia.conversion.OfficeConverter.ConverterBusyException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.lang.ProcessBuilder.Redirect.DISCARD;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedLinesOf;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;

class OfficeConverterTest {
    private static final Path SOFFICE = Path.of("/usr/bin/soffice");

    private final List<ProcessBuilder> started = new CopyOnWriteArrayList<>();

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    private OfficeConverter converter(Map<String, String> environment, OfficeConverter.ProcessStarter starter) {
        return new OfficeConverter(new DocumentConversionConfig(environment(environment)), () -> Optional.of(SOFFICE), builder -> {
            started.add(builder);
            return starter.start(builder);
        });
    }

    /** A stand-in for soffice that writes the converted file, as the real one does, and exits with the given code. */
    private static OfficeConverter.ProcessStarter soffice(int exitCode, String errorOutput, boolean writesOutput) {
        return builder -> {
            var command = builder.command();
            if (writesOutput) {
                var format = command.get(command.indexOf("--convert-to") + 1);
                write(StubProcess.outputOf(builder), "converted %s".formatted(format));
            }
            write(builder.redirectError().file().toPath(), errorOutput);
            return new StubProcess(exitCode, true);
        };
    }

    private static void write(Path path, String content) {
        try {
            Files.writeString(path, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void isAvailable_shouldBeFalseWithAnError_whenLibreOfficeIsMissing() {
        var converter = new OfficeConverter(new DocumentConversionConfig(environment(Map.of())), Optional::empty, soffice(0, "", true));

        var logged = loggedLinesOf(OfficeConverter.class, () -> assertThat(converter.isAvailable()).isFalse());

        assertThat(logged).containsExactly("ERROR The LibreOffice binary (soffice) is missing; no office document can be converted.");
    }

    @Test
    void isAvailable_shouldBeTrue_whenLibreOfficeIsInstalled() {
        var converter = converter(Map.of(), soffice(0, "", true));

        var logged = loggedMessagesOf(OfficeConverter.class, () -> assertThat(converter.isAvailable()).isTrue());

        assertThat(logged).isEmpty();
    }

    @Test
    void toPdf_shouldRunSofficeHeadless_withAFreshProfile_onTheSourceUnderAFixedNameInATemporaryDirectory() {
        var converter = converter(Map.of(), soffice(0, "", true));

        var pdf = converter.toPdf("source".getBytes(UTF_8), "../unsafe name.DOCX");

        assertThat(new String(pdf, UTF_8)).isEqualTo("converted pdf");
        var builder = started.getFirst();
        var command = builder.command();
        assertThat(command.getFirst()).isEqualTo(SOFFICE.toString());
        assertThat(command.subList(1, 6)).containsExactly("--headless", "--nologo", "--nodefault", "--norestore", "--nofirststartwizard");
        assertThat(command.get(6)).startsWith("-env:UserInstallation=file:");
        assertThat(command.subList(7, 10)).containsExactly("--convert-to", "pdf", "--outdir");
        var source = Path.of(command.getLast());
        assertThat(source.getFileName()).hasToString("document.docx");
        assertThat(source.getParent().getFileName().toString()).startsWith("convert-");
        assertThat(Path.of(command.get(10))).isEqualTo(source.getParent().resolve("out"));
        assertThat(builder.redirectOutput()).isEqualTo(DISCARD);
    }

    @Test
    void toPdf_shouldStartSofficeOnAProfileThatLoadsNoLinkedContentAndReachesNoNetwork() {
        var profiles = new CopyOnWriteArrayList<String>();
        var converter = converter(Map.of(), builder -> {
            var profile = Path.of(URI.create(builder.command().get(6).substring("-env:UserInstallation=".length())));
            profiles.add(Files.readString(profile.resolve("user").resolve("registrymodifications.xcu")));
            return soffice(0, "", true).start(builder);
        });

        converter.toPdf("source".getBytes(UTF_8), "guide.docx");

        assertThat(profiles).singleElement().satisfies(profile -> assertThat(profile)
                .contains("<prop oor:name=\"BlockUntrustedRefererLinks\" oor:op=\"fuse\"><value>true</value></prop>")
                .contains("<prop oor:name=\"DisableMacrosExecution\" oor:op=\"fuse\"><value>true</value></prop>")
                .contains("<prop oor:name=\"MacroSecurityLevel\" oor:op=\"fuse\"><value>3</value></prop>")
                .contains("/org.openoffice.Office.Writer/Content/Update\"><prop oor:name=\"Link\" oor:op=\"fuse\"><value>2</value>")
                .contains("/org.openoffice.Office.Calc/Content/Update\"><prop oor:name=\"Link\" oor:op=\"fuse\"><value>1</value>")
                .contains("<prop oor:name=\"ooInetProxyType\" oor:op=\"fuse\"><value>1</value></prop>")
                .contains("<prop oor:name=\"ooInetHTTPProxyPort\" oor:op=\"fuse\"><value>9</value></prop>")
                .contains("<prop oor:name=\"ooInetHTTPSProxyPort\" oor:op=\"fuse\"><value>9</value></prop>"));
    }

    @Test
    void toPdf_shouldRemoveTheTemporaryDirectoriesAfterwards() {
        var converter = converter(Map.of(), soffice(0, "", true));

        converter.toPdf("source".getBytes(UTF_8), "guide.docx");

        var command = started.getFirst().command();
        assertThat(Path.of(command.getLast()).getParent()).doesNotExist();
        assertThat(Path.of(URI.create(command.get(6).substring("-env:UserInstallation=".length())))).doesNotExist();
    }

    @Test
    void toPdf_shouldNameTheSourceDocument_whenTheFileNameHasNoExtension() {
        var converter = converter(Map.of(), soffice(0, "", true));

        converter.toPdf("source".getBytes(UTF_8), "folder/");

        assertThat(Path.of(started.getFirst().command().getLast()).getFileName()).hasToString("document");
    }

    @Test
    void toXlsx_shouldAskSofficeForAWorkbook() {
        var converter = converter(Map.of(), soffice(0, "", true));

        var workbook = converter.toXlsx("source".getBytes(UTF_8), "legacy.xls");

        assertThat(new String(workbook, UTF_8)).isEqualTo("converted xlsx");
        var command = started.getFirst().command();
        assertThat(command.get(command.indexOf("--convert-to") + 1)).isEqualTo("xlsx");
    }

    @Test
    void toXlsx_shouldFail_whenSofficeProducesNoFile() {
        var converter = converter(Map.of(), soffice(0, "", false));

        assertThatThrownBy(() -> converter.toXlsx("source".getBytes(UTF_8), "legacy.xls"))
                .isInstanceOf(ConversionFailedException.class)
                .hasMessage("soffice produced no XLSX for 'legacy.xls'.");
    }

    @Test
    void toPdf_shouldFailWithTheExitCodeAndTheErrorOutput_whenSofficeFails() {
        var converter = converter(Map.of(), soffice(77, "  broken input \n", false));

        assertThatThrownBy(() -> converter.toPdf("source".getBytes(UTF_8), "guide.docx"))
                .isInstanceOf(ConversionFailedException.class)
                .hasMessage("soffice exited with 77: broken input");
    }

    @Test
    void toPdf_shouldKillTheProcess_whenItOutlivesTheTimeout() {
        var process = new StubProcess(0, false);
        var converter = converter(Map.of("CONVERSION_TIMEOUT_SECONDS", "7"), _ -> process);

        assertThatThrownBy(() -> converter.toPdf("source".getBytes(UTF_8), "guide.docx"))
                .isInstanceOf(ConversionFailedException.class)
                .hasMessage("Converting 'guide.docx' timed out after 7 seconds.");
        assertThat(process.waitedSeconds).containsExactly(7L, 5L);
        assertThat(process.destroyed).isTrue();
    }

    @Test
    void toPdf_shouldFailWithAnIoError_notAFailedConversion_whenTheProcessCannotStart() {
        var converter = converter(Map.of(), _ -> {
            throw new IOException("cannot run soffice");
        });

        assertThatThrownBy(() -> converter.toPdf("source".getBytes(UTF_8), "guide.docx"))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessage("Converting 'guide.docx' failed: cannot run soffice");
        assertThat(Path.of(started.getFirst().command().getLast()).getParent()).doesNotExist();
    }

    @Test
    void toPdf_shouldFail_whenLibreOfficeIsMissingAtTheTimeOfConversion() {
        var converter = new OfficeConverter(new DocumentConversionConfig(environment(Map.of())), Optional::empty, soffice(0, "", true));

        assertThatThrownBy(() -> converter.toPdf("source".getBytes(UTF_8), "guide.docx"))
                .isInstanceOf(ConversionFailedException.class)
                .hasMessage("The LibreOffice binary (soffice) is missing.");
    }

    @Test
    void toPdf_shouldKillTheProcessAndKeepTheInterrupt_whenInterruptedWhileWaiting() {
        var process = new StubProcess(0, false);
        process.interruptWait = true;
        var converter = converter(Map.of(), _ -> process);

        assertThatThrownBy(() -> converter.toPdf("source".getBytes(UTF_8), "guide.docx"))
                .isInstanceOf(CancellationException.class)
                .hasMessage("Converting 'guide.docx' was interrupted")
                .hasCauseInstanceOf(InterruptedException.class);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        assertThat(process.destroyed).isTrue();
    }

    @Test
    void toPdf_shouldLetAnErrorThroughUnchanged_andFreeItsConversionSlot() {
        var error = new OutOfMemoryError("no memory for the process");
        var attempts = new AtomicInteger();
        var converter = converter(Map.of("CONVERSION_CONCURRENCY", "1"), builder -> {
            if (attempts.getAndIncrement() == 0) {
                throw error;
            }
            return soffice(0, "", true).start(builder);
        });

        assertThatThrownBy(() -> converter.toPdf("source".getBytes(UTF_8), "guide.docx")).isSameAs(error);
        assertThat(Path.of(started.getFirst().command().getLast()).getParent()).doesNotExist();
        assertThat(new String(converter.toPdf("source".getBytes(UTF_8), "guide.docx"), UTF_8)).isEqualTo("converted pdf");
    }

    @Test
    void toPdf_shouldRunNoMoreConversionsAtOnceThanConfigured() throws Exception {
        var release = new CountDownLatch(1);
        var firstStarted = new CountDownLatch(1);
        var converter = converter(Map.of("CONVERSION_CONCURRENCY", "1"), builder -> {
            soffice(0, "", true).start(builder);
            firstStarted.countDown();
            return new BlockingProcess(release);
        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> converter.toPdf("one".getBytes(UTF_8), "one.docx"));
            assertThat(firstStarted.await(10, SECONDS)).isTrue();
            var waitingThread = new CopyOnWriteArrayList<Thread>();
            var second = executor.submit(() -> {
                waitingThread.add(Thread.currentThread());
                return converter.toPdf("two".getBytes(UTF_8), "two.docx");
            });
            awaitBlocked(waitingThread);

            assertThat(started).hasSize(1);
            release.countDown();
            first.get(10, SECONDS);
            second.get(10, SECONDS);
        }
        assertThat(started).hasSize(2);
    }

    @Test
    void toPdf_shouldThrowACancellationAndKeepTheInterrupt_whenInterruptedWhileWaitingForAConversionSlot() throws Exception {
        var release = new CountDownLatch(1);
        var firstStarted = new CountDownLatch(1);
        var converter = converter(Map.of("CONVERSION_CONCURRENCY", "1"), builder -> {
            soffice(0, "", true).start(builder);
            firstStarted.countDown();
            return new BlockingProcess(release);
        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> converter.toPdf("one".getBytes(UTF_8), "one.docx"));
            assertThat(firstStarted.await(10, SECONDS)).isTrue();
            var waitingThread = new CopyOnWriteArrayList<Thread>();
            var interruptKept = new AtomicBoolean();
            var second = executor.submit(() -> {
                waitingThread.add(Thread.currentThread());
                try {
                    converter.toPdf("two".getBytes(UTF_8), "two.docx");
                } finally {
                    interruptKept.set(Thread.currentThread().isInterrupted());
                }
                return null;
            });
            awaitBlocked(waitingThread);
            waitingThread.getFirst().interrupt();

            assertThatThrownBy(() -> second.get(10, SECONDS)).hasCauseInstanceOf(CancellationException.class);
            assertThat(interruptKept).isTrue();
            release.countDown();
            first.get(10, SECONDS);
        }
        assertThat(started).hasSize(1);
    }

    @Test
    void toPdf_shouldRefuseAsBusy_whenNoConversionSlotFreesWithinTheTimeout() throws Exception {
        var release = new CountDownLatch(1);
        var firstStarted = new CountDownLatch(1);
        var converter = converter(Map.of("CONVERSION_CONCURRENCY", "1", "CONVERSION_TIMEOUT_SECONDS", "1"), builder -> {
            firstStarted.countDown();
            try {
                assertThat(release.await(10, SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            return soffice(0, "", true).start(builder);
        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> converter.toPdf("one".getBytes(UTF_8), "one.docx"));
            assertThat(firstStarted.await(10, SECONDS)).isTrue();

            assertThatThrownBy(() -> converter.toPdf("two".getBytes(UTF_8), "two.docx"))
                    .isInstanceOf(ConverterBusyException.class)
                    .hasMessage("No conversion slot freed within 1 seconds for 'two.docx'.");
            release.countDown();
            assertThat(new String(first.get(10, SECONDS), UTF_8)).isEqualTo("converted pdf");
        }
        assertThat(started).hasSize(1);
    }

    private static void awaitBlocked(List<Thread> holder) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (!holder.isEmpty() && holder.getFirst().getState() == Thread.State.TIMED_WAITING) {
                return;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("The second conversion never waited for a slot");
    }

    /** A process that finishes successfully once the latch is released. */
    private static final class BlockingProcess extends Process {
        private final CountDownLatch release;

        BlockingProcess(CountDownLatch release) {
            this.release = release;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return release.await(timeout, unit);
        }

        @Override
        public int waitFor() throws InterruptedException {
            release.await();
            return 0;
        }

        @Override
        public int exitValue() {
            return 0;
        }

        @Override
        public void destroy() {
            release.countDown();
        }

        @Override
        public Stream<ProcessHandle> descendants() {
            return Stream.empty();
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }
    }
}
