package com.dcp.e2e;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Stops and starts one service for the failure scenarios (R4). The deployment decides how: the
 * command template in {@code e2e.control} (or {@code E2E_CONTROL}) gets {@code {action}} ({@code stop},
 * {@code kill} or {@code start}) and {@code {service}} (for example {@code order-service}) substituted,
 * and must return only once the action is complete (for {@code start}: the service is ready). It runs
 * from the repository root ({@code e2e.root}, set by the build), so paths like
 * {@code e2e-tests/scripts/...} resolve the same from Maven and from an IDE.
 *
 * <ul>
 *   <li>Host JVMs: {@code bash e2e-tests/scripts/host-services.sh {action} {service}}</li>
 *   <li>Compose {@code services} profile (CI): {@code bash e2e-tests/scripts/compose-services.sh {action} {service}}</li>
 * </ul>
 *
 * The failure scenarios are part of the suite; without a control command they fail, they are not
 * skipped.
 */
final class ServiceControl {

    private ServiceControl() {
    }

    static void kill(String service) {
        run("kill", service);
    }

    static void start(String service) {
        run("start", service);
    }

    private static void run(String action, String service) {
        String template = Platform.setting("e2e.control", "E2E_CONTROL", "");
        if (template.isBlank()) {
            throw new IllegalStateException("Set -De2e.control (or E2E_CONTROL) to a command template with "
                    + "{action} and {service}; see e2e-tests/scripts");
        }
        List<String> command = new ArrayList<>();
        for (String part : template.trim().split("\\s+")) {
            command.add(part.replace("{action}", action).replace("{service}", service));
        }
        try {
            Process process = new ProcessBuilder(command).directory(repositoryRoot()).inheritIO().start();
            if (!process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IllegalStateException(action + " " + service + " did not finish within 5 minutes");
            }
            if (process.exitValue() != 0) {
                throw new IllegalStateException(action + " " + service + " failed with exit code "
                        + process.exitValue());
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot run " + command, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static File repositoryRoot() {
        String root = System.getProperty("e2e.root", "");
        if (!root.isBlank()) {
            return new File(root);
        }
        File here = new File("").getAbsoluteFile();
        return new File(here, "e2e-tests").isDirectory() ? here : here.getParentFile();
    }
}
