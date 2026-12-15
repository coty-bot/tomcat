/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.tomcat.integration.distribution;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;

import org.apache.catalina.startup.LoggingBaseTest;
import org.apache.tomcat.integration.distribution.TesterDistribution.LaunchedProcess;

/**
 * Base class for tests of the scripts in the bin directory of the Tomcat distribution. Each test gets its own
 * CATALINA_BASE. These tests are not run by default. Run them with {@code ant test -Dtest.profile=distribution}.
 */
public abstract class DistributionBaseTest extends LoggingBaseTest {

    /*
     * Text that must not appear in the output or the logs of a Tomcat instance that started and stopped normally.
     */
    private static final String[] ERROR_MARKERS = { "SEVERE", "AccessControlException", "Exception in thread" };

    private TesterDistribution distribution;
    private File testDirectory;


    @Before
    @Override
    public void setUp() throws Exception {
        super.setUp();
        // Skip before creating anything if the distribution has not been built
        TesterDistribution.getDistributionHome();
    }


    @After
    @Override
    public void tearDown() throws Exception {
        if (distribution != null) {
            distribution.cleanUp();
            distribution = null;
        }
        if (testDirectory != null) {
            // The test directory is deleted recursively, following links. Never delete anything outside of it.
            TesterDistribution.removeLinks(testDirectory);
            testDirectory = null;
        }
        super.tearDown();
    }


    /**
     * @return The directory for the files of the current test. It is deleted when the test ends.
     */
    protected File getTestDirectory() {
        if (testDirectory == null) {
            testDirectory = new File(getTemporaryDirectory(), testName.getMethodName());
            addDeleteOnTearDown(testDirectory);
        }
        return testDirectory;
    }


    /**
     * Creates the CATALINA_BASE for the current test.
     *
     * @return The distribution configured to use a new CATALINA_BASE
     *
     * @throws IOException If the CATALINA_BASE cannot be created
     */
    protected TesterDistribution getDistribution() throws IOException {
        return getDistribution(testName.getMethodName());
    }


    /**
     * Creates the CATALINA_BASE for the current test in a directory with the given name.
     *
     * @param baseName The name of the directory to use for CATALINA_BASE
     *
     * @return The distribution configured to use a new CATALINA_BASE
     *
     * @throws IOException If the CATALINA_BASE cannot be created
     */
    protected TesterDistribution getDistribution(String baseName) throws IOException {
        Assert.assertNull("Only one CATALINA_BASE per test is supported", distribution);
        distribution = new TesterDistribution(new File(getTestDirectory(), baseName));
        return distribution;
    }


    /**
     * Starts Tomcat in the foreground with "catalina run", checks that it serves the ROOT web application, stops it
     * with "catalina stop" and checks that the process started with "catalina run" ends and that nothing was logged
     * that indicates an error.
     *
     * @param dist    The distribution to test
     * @param options Additional options for "catalina run", e.g. "-security"
     *
     * @return The process that ran Tomcat
     *
     * @throws Exception If the test fails
     */
    protected LaunchedProcess doTestRunAndStop(TesterDistribution dist, String... options) throws Exception {
        return doTestRunAndStop(dist, null, null, options);
    }


    /**
     * Starts Tomcat in the foreground with "catalina run", checks that it serves the ROOT web application, performs any
     * further checks, stops it with "catalina stop" and checks that the process started with "catalina run" ends and
     * that nothing was logged that indicates an error.
     *
     * @param dist    The distribution to test
     * @param script  The catalina script to use, or {@code null} for the one in CATALINA_HOME
     * @param checks  Checks to perform while Tomcat is running, or {@code null}
     * @param options Additional options for "catalina run", e.g. "-security"
     *
     * @return The process that ran Tomcat
     *
     * @throws Exception If the test fails
     */
    protected LaunchedProcess doTestRunAndStop(TesterDistribution dist, File script, RunningCheck checks,
            String... options) throws Exception {
        String[] args = new String[options.length + 1];
        args[0] = "run";
        System.arraycopy(options, 0, args, 1, options.length);
        LaunchedProcess tomcat = dist.launch(script == null ? dist.getScript("catalina") : script, args);
        dist.waitForHttp("/", 200, tomcat);
        if (checks != null) {
            checks.check(dist);
        }

        LaunchedProcess stop = dist.run("catalina", "stop");
        Assert.assertEquals("catalina stop failed\n" + dist.getDiagnostics(), 0, stop.exitValue());

        int exit = tomcat.waitForExit();
        Assert.assertEquals("Unexpected exit code from catalina run\n" + dist.getDiagnostics(), 0, exit);
        assertNoErrors(dist, tomcat);
        return tomcat;
    }


    /**
     * Checks the output of the process that ran Tomcat, and the log files, for text that indicates an error. A start
     * that succeeds may still log errors, e.g. for a web application that failed to start or a permission that the
     * security policy does not grant.
     *
     * @param dist   The distribution
     * @param tomcat The process that ran Tomcat
     */
    protected void assertNoErrors(TesterDistribution dist, LaunchedProcess tomcat) {
        String text = tomcat.getOutput() + "\n" + dist.getLogs();
        List<String> errors = new ArrayList<>();
        for (String line : text.split("\r?\n")) {
            for (String marker : ERROR_MARKERS) {
                if (line.contains(marker)) {
                    errors.add(line);
                    break;
                }
            }
        }
        Assert.assertTrue("Errors logged:\n" + String.join("\n", errors) + "\n\n" + dist.getDiagnostics(),
                errors.isEmpty());
    }


    /**
     * Asserts the status code of a request to the running Tomcat instance.
     *
     * @param dist     The distribution
     * @param path     The path to request
     * @param expected The expected status code
     *
     * @throws IOException If the request fails
     */
    protected static void assertStatus(TesterDistribution dist, String path, int expected) throws IOException {
        Assert.assertEquals("Unexpected status for [" + path + "]\n" + dist.getDiagnostics(), expected,
                dist.getStatus(path));
    }


    /**
     * Checks to perform while Tomcat is running.
     */
    @FunctionalInterface
    protected interface RunningCheck {
        void check(TesterDistribution dist) throws Exception;
    }
}
