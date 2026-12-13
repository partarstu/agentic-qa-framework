// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.quaia.UiTestAgentConfig;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.agents.UiStateCheckAgent;
import org.quaia.core.exceptions.ToolExecutionException;
import org.apache.commons.io.IOUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.util.Map;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.awt.Desktop.getDesktop;
import static java.awt.Desktop.isDesktopSupported;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.*;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.utils.CommonUtils.*;

@UiAgentRequestScope
public class CommonTools extends UiAbstractTools {
    private static final int BROWSER_OPEN_TIME_SECONDS = 1;
    private static final Logger LOG = LoggerFactory.getLogger(CommonTools.class);
    private static final String HTTP_PROTOCOL = "http://";
    private static final String OS_NAME_SYS_PROPERTY = "os.name";
    private static final String HTTPS_PROTOCOL = "https://";
    private static final Set<String> PANEL_SECRET_ENV_VARS = Set.of("PANEL_PASSWORD", "PANEL_TLS_CERT", "PANEL_TLS_KEY");
    private static Process browserProcess;
    private static final Object LOCK = new Object();

    private final UiTestAgentConfig uiTestAgentConfig;

    public CommonTools(UiStateCheckAgent uiStateCheckAgent, UiTestAgentConfig uiTestAgentConfig) {
        super(uiStateCheckAgent);
        this.uiTestAgentConfig = uiTestAgentConfig;
    }

    @Tool(value = "Waits the specified amount of seconds. Use this tool when you need to wait after some action.")
    public void waitSeconds(@P(value = "The specific amount of seconds to wait.") int secondsAmount) {
        try {
            sleepSeconds(secondsAmount);
        } catch (Exception e) {
            throw new ToolExecutionException("Failed to wait for " + secondsAmount + " seconds: " + e.getMessage(), UNKNOWN);
        }
    }

    @Tool(value = "Opens the default browser with the specified URL. Use this tool to navigate to a web page.")
    public void openBrowser(@P(value = "The URL to open in the browser.") String url) {
        synchronized (LOCK) {
            requireNonBlank(url, "URL must be provided");

            String sanitizedUrl = url;
            if (!sanitizedUrl.toLowerCase().startsWith(HTTP_PROTOCOL) && !sanitizedUrl.toLowerCase().startsWith(HTTPS_PROTOCOL)) {
                LOG.warn("Provided URL '{}' doesn't have the protocol defined, using HTTP as the default one", sanitizedUrl);
                sanitizedUrl = HTTP_PROTOCOL + sanitizedUrl;
            }

            URL finalUrl;
            try {
                finalUrl = URI.create(sanitizedUrl).toURL();
            } catch (MalformedURLException e) {
                throw retryable("Invalid URL format: " + e.getMessage());
            }

            try {
                closeBrowser();
                String os = System.getProperty(OS_NAME_SYS_PROPERTY).toLowerCase();
                if (os.contains("linux")) {
                    String[] command = buildBrowserStartupCommand(finalUrl.toString());
                    LOG.debug("Executing command: {}", String.join(" ", command));
                    var processBuilder = new ProcessBuilder(command);
                    removePanelSecrets(processBuilder.environment());
                    browserProcess = processBuilder.start();
                    if (!browserProcess.isAlive()) {
                        var errorMessage = "Failed to open browser. Error: %s\n"
                                .formatted(IOUtils.toString(browserProcess.getErrorStream(), UTF_8));
                        throw retryable(errorMessage);
                    }
                } else if (isDesktopSupported() && getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    getDesktop().browse(finalUrl.toURI());
                } else {
                    LOG.debug(
                            "Java AWT Desktop is not supported on the current OS, falling back to alternative method.");
                    throw new ToolExecutionException("Current OS doesn't support opening a browser.",
                            NON_RETRYABLE_ERROR);
                }
                sleepSeconds(BROWSER_OPEN_TIME_SECONDS);
            } catch (Exception e) {
                throw rethrowAsToolException(e, "opening browser");
            }
        }
    }

    @Tool(value = "Closes the currently open browser instance. Use this tool when you need to close the browser.")
    public void closeBrowser() {
        synchronized (LOCK) {
            try {
                if (browserProcess != null && browserProcess.isAlive()) {
                    browserProcess.destroy();
                    try {
                        browserProcess.waitFor(); // Wait for the process to terminate
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new ToolExecutionException("Interrupted while waiting for browser to close", UNKNOWN);
                    }
                }
            } catch (Exception e) {
                throw rethrowAsToolException(e, "closing browser");
            }
        }
    }

    // The agent runs the browser it drives with its own environment, which must not hand the panel secrets to the page under test
    static void removePanelSecrets(Map<String, String> environment) {
        environment.keySet().removeAll(PANEL_SECRET_ENV_VARS);
    }

    // Only reached for Linux: openBrowser uses Desktop.browse on Windows/macOS, so this builds the Linux launch command.
    String[] buildBrowserStartupCommand(String url) {
        return new String[]{
                uiTestAgentConfig.getBrowserCommand(),
                "--no-sandbox",
                "--test-type",
                "--no-first-run",
                "--no-default-browser-check",
                // closeBrowser ends Chrome uncleanly; its "Restore pages?" bubble would then cover elements of the next test
                "--hide-crash-restore-bubble",
                // The image pins its Chrome release, whose "Can't update Chrome" bubble would cover the page's top-right corner
                "--simulate-outdated-no-au=Tue, 31 Dec 2099 23:59:59 GMT",
                "--start-maximized",
                "--disable-gpu",
                "--disable-dev-shm-usage",
                "--force-device-scale-factor=1",
                "--in-process-gpu",
                url
        };
    }
}
