// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** A stand-in for a finished or hanging soffice process, whose waits answer at once. */
final class StubProcess extends Process {
    private final int exitCode;
    private final boolean finishes;
    final List<Long> waitedSeconds = new ArrayList<>();
    volatile boolean destroyed;
    boolean interruptWait;

    StubProcess(int exitCode, boolean finishes) {
        this.exitCode = exitCode;
        this.finishes = finishes;
    }

    @Override
    public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        waitedSeconds.add(unit.toSeconds(timeout));
        if (interruptWait && !destroyed) {
            throw new InterruptedException("interrupted while converting");
        }
        return finishes || destroyed;
    }

    @Override
    public int waitFor() {
        return exitCode;
    }

    @Override
    public int exitValue() {
        return exitCode;
    }

    @Override
    public void destroy() {
        destroyed = true;
    }

    @Override
    public Process destroyForcibly() {
        destroyed = true;
        return this;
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

    /** The file the conversion this builder starts writes: the source's name with the target's extension, in the output directory. */
    static Path outputOf(ProcessBuilder builder) {
        var command = builder.command();
        var name = Path.of(command.getLast()).getFileName().toString();
        var stem = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name;
        var format = command.get(command.indexOf("--convert-to") + 1);
        return Path.of(command.get(command.indexOf("--outdir") + 1)).resolve("%s.%s".formatted(stem, format));
    }
}
