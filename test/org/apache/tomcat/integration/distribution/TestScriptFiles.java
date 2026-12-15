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
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import org.apache.catalina.startup.LoggingBaseTest;

/**
 * Checks the scripts of the distribution, and of the release archives if they have been built, without running them.
 * These tests check both the .sh and the .bat scripts on every platform.
 */
public class TestScriptFiles extends LoggingBaseTest {

    private static final Pattern GOTO = Pattern.compile("\\bgoto\\s+:?([^\\s\"&|()]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CALL_LABEL = Pattern.compile("\\bcall\\s+:([^\\s\"&|()]+)", Pattern.CASE_INSENSITIVE);

    /*
     * The scripts that only exist for one platform.
     */
    private static final String SH_ONLY = "daemon.sh";
    private static final String BAT_ONLY = "service.bat";


    private static File[] getScripts(String extension) {
        File[] scripts = new File(TesterDistribution.getDistributionHome(), "bin").listFiles(
                (dir, name) -> name.endsWith(extension));
        Assert.assertNotNull(scripts);
        Assert.assertTrue("No " + extension + " scripts found", scripts.length > 0);
        return scripts;
    }


    /*
     * The .sh scripts must use LF and the .bat scripts CRLF. cmd.exe may not find a label in a batch file that uses LF
     * line endings. The repository does not enforce line endings, the build does.
     */
    @Test
    public void testLineEndings() throws Exception {
        List<String> failures = new ArrayList<>();
        for (File script : getScripts(".sh")) {
            checkLineEndings(script.getName(), Files.readAllBytes(script.toPath()), false, failures);
        }
        for (File script : getScripts(".bat")) {
            checkLineEndings(script.getName(), Files.readAllBytes(script.toPath()), true, failures);
        }
        Assert.assertTrue(String.join("\n", failures), failures.isEmpty());
    }


    private static void checkLineEndings(String name, byte[] content, boolean crlf, List<String> failures) {
        if (content.length > 2 && content[0] == (byte) 0xEF && content[1] == (byte) 0xBB && content[2] == (byte) 0xBF) {
            failures.add(name + " starts with a byte order mark");
        }
        if (!crlf && !new String(content, StandardCharsets.ISO_8859_1).startsWith("#!")) {
            failures.add(name + " does not start with #!");
        }
        for (int i = 0; i < content.length; i++) {
            if (crlf && content[i] == '\n' && (i == 0 || content[i - 1] != '\r')) {
                failures.add(name + " has a line that does not end with CRLF");
                return;
            }
            if (!crlf && content[i] == '\r') {
                failures.add(name + " contains CR");
                return;
            }
        }
    }


    /*
     * Every script, other than those that are specific to a platform, must be provided for both platforms.
     */
    @Test
    public void testScriptsProvidedForBothPlatforms() {
        Set<String> sh = new TreeSet<>();
        for (File script : getScripts(".sh")) {
            if (!script.getName().equals(SH_ONLY)) {
                sh.add(script.getName().substring(0, script.getName().length() - 3));
            }
        }
        Set<String> bat = new TreeSet<>();
        for (File script : getScripts(".bat")) {
            if (!script.getName().equals(BAT_ONLY)) {
                bat.add(script.getName().substring(0, script.getName().length() - 4));
            }
        }
        Assert.assertEquals(sh, bat);
    }


    /*
     * Every goto and call of a label in a batch file must refer to a label in that file.
     */
    @Test
    public void testBatchFileLabels() throws Exception {
        List<String> failures = new ArrayList<>();
        for (File script : getScripts(".bat")) {
            Set<String> labels = new HashSet<>();
            Map<String,Integer> targets = new LinkedHashMap<>();
            String[] lines = TesterDistribution.readFile(script).split("\r?\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                String lower = line.toLowerCase(Locale.ENGLISH);
                if (line.startsWith("::") || lower.startsWith("rem ") || lower.startsWith("@rem ") ||
                        lower.equals("rem")) {
                    continue;
                }
                if (line.startsWith(":")) {
                    labels.add(line.substring(1).split("\\s")[0].toLowerCase(Locale.ENGLISH));
                    continue;
                }
                for (Pattern p : new Pattern[] { GOTO, CALL_LABEL }) {
                    Matcher m = p.matcher(line);
                    while (m.find()) {
                        String target = m.group(1).toLowerCase(Locale.ENGLISH);
                        // :eof is built in. A target from a variable cannot be checked.
                        if (!target.equals("eof") && target.indexOf('%') == -1) {
                            targets.putIfAbsent(target, Integer.valueOf(i + 1));
                        }
                    }
                }
            }
            for (Map.Entry<String,Integer> target : targets.entrySet()) {
                if (!labels.contains(target.getKey())) {
                    failures.add(script.getName() + ":" + target.getValue() + " refers to missing label [" +
                            target.getKey() + "]");
                }
            }
        }
        Assert.assertTrue(String.join("\n", failures), failures.isEmpty());
    }


    /*
     * Checks the zip and tar.gz release archives if they have been built (ant package-zip package-tgz). The files that
     * are not scripts are not checked as they are not used to start Tomcat.
     */
    @Test
    public void testReleaseArchives() throws Exception {
        File release = new File(LoggingBaseTest.getBuildDirectory().getAbsoluteFile().getParentFile(), "release");
        List<File> archives = new ArrayList<>();
        File[] versions = release.listFiles();
        if (versions != null) {
            for (File version : versions) {
                File[] files = new File(version, "bin").listFiles((dir, name) ->
                        (name.endsWith(".zip") || name.endsWith(".tar.gz")) && !name.contains("-windows-") &&
                        !name.contains("-deployer") && !name.contains("-embed") && !name.contains("-fulldocs") &&
                        !name.contains("-src"));
                if (files != null) {
                    for (File file : files) {
                        archives.add(file);
                    }
                }
            }
        }
        Assume.assumeFalse("No release archives found in [" + release + "], run ant package-zip package-tgz",
                archives.isEmpty());

        // The scripts that should be in the archives
        Set<String> expectedScripts = new TreeSet<>();
        for (File script : getScripts(".sh")) {
            expectedScripts.add("bin/" + script.getName());
        }
        for (File script : getScripts(".bat")) {
            if (!script.getName().equals(BAT_ONLY)) {
                expectedScripts.add("bin/" + script.getName());
            }
        }

        List<String> failures = new ArrayList<>();
        for (File archive : archives) {
            Map<String,ArchiveEntry> entries =
                    archive.getName().endsWith(".zip") ? readZip(archive) : readTarGz(archive);
            Set<String> scripts = new TreeSet<>();
            for (ArchiveEntry entry : entries.values()) {
                String name = entry.name;
                String context = archive.getName() + "!" + name;
                if (name.startsWith("bin/") && (name.endsWith(".sh") || name.endsWith(".bat"))) {
                    scripts.add(name);
                    checkLineEndings(context, entry.content, name.endsWith(".bat"), failures);
                }
                int expectedMode;
                if (name.startsWith("conf/")) {
                    expectedMode = 0600;
                } else if (name.startsWith("bin/") && name.endsWith(".sh")) {
                    expectedMode = 0750;
                } else if (name.startsWith("bin/") || name.startsWith("lib/")) {
                    expectedMode = 0640;
                } else {
                    continue;
                }
                if (entry.mode != expectedMode) {
                    failures.add(context + " has mode " + Integer.toOctalString(entry.mode) + ", expected " +
                            Integer.toOctalString(expectedMode));
                }
            }
            if (!scripts.equals(expectedScripts)) {
                failures.add(archive.getName() + " contains scripts " + scripts + ", expected " + expectedScripts);
            }
        }
        Assert.assertTrue(String.join("\n", failures), failures.isEmpty());
    }


    /*
     * A file in a release archive. The name is relative to the top level directory of the archive.
     */
    private static class ArchiveEntry {
        private final String name;
        private final int mode;
        private final byte[] content;

        ArchiveEntry(String name, int mode, byte[] content) {
            this.name = name;
            this.mode = mode;
            this.content = content;
        }
    }


    private static String stripTopLevel(String name) {
        int slash = name.indexOf('/');
        return slash == -1 ? "" : name.substring(slash + 1);
    }


    /*
     * java.util.zip does not provide the Unix file mode so read it from the central directory.
     */
    private static Map<String,ArchiveEntry> readZip(File file) throws IOException {
        Map<String,Integer> modes = new LinkedHashMap<>();
        byte[] zip = Files.readAllBytes(file.toPath());
        int eocd = -1;
        for (int i = zip.length - 22; i >= 0; i--) {
            if (readInt(zip, i, 4) == 0x06054b50) {
                eocd = i;
                break;
            }
        }
        Assert.assertTrue(file + " has no end of central directory", eocd >= 0);
        int count = readInt(zip, eocd + 10, 2);
        int pos = readInt(zip, eocd + 16, 4);
        for (int i = 0; i < count; i++) {
            Assert.assertEquals(0x02014b50, readInt(zip, pos, 4));
            int madeBy = readInt(zip, pos + 4, 2) >> 8;
            int nameLength = readInt(zip, pos + 28, 2);
            int extraLength = readInt(zip, pos + 30, 2);
            int commentLength = readInt(zip, pos + 32, 2);
            int externalAttributes = readInt(zip, pos + 38, 4);
            String name = new String(zip, pos + 46, nameLength, StandardCharsets.UTF_8);
            // 3 is Unix
            modes.put(name, Integer.valueOf(madeBy == 3 ? (externalAttributes >>> 16) & 07777 : -1));
            pos += 46 + nameLength + extraLength + commentLength;
        }

        Map<String,ArchiveEntry> entries = new LinkedHashMap<>();
        try (ZipFile zipFile = new ZipFile(file)) {
            Enumeration<? extends ZipEntry> e = zipFile.entries();
            while (e.hasMoreElements()) {
                ZipEntry entry = e.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                byte[] content;
                try (InputStream is = zipFile.getInputStream(entry)) {
                    content = TesterDistribution.readAllBytes(is);
                }
                String name = stripTopLevel(entry.getName());
                entries.put(name, new ArchiveEntry(name, modes.get(entry.getName()).intValue(), content));
            }
        }
        return entries;
    }


    private static int readInt(byte[] b, int offset, int length) {
        int result = 0;
        for (int i = length - 1; i >= 0; i--) {
            result = (result << 8) | (b[offset + i] & 0xFF);
        }
        return result;
    }


    /*
     * A minimal tar reader as the JRE does not provide one. Supports the GNU long name entries Ant uses.
     */
    private static Map<String,ArchiveEntry> readTarGz(File file) throws IOException {
        Map<String,ArchiveEntry> entries = new LinkedHashMap<>();
        try (InputStream is = new GZIPInputStream(new FileInputStream(file))) {
            byte[] header = new byte[512];
            String longName = null;
            while (readFully(is, header)) {
                if (header[0] == 0) {
                    // End of archive
                    break;
                }
                String name = readString(header, 0, 100);
                String prefix = readString(header, 345, 155);
                int mode = (int) readOctal(header, 100, 8) & 07777;
                long size = readOctal(header, 124, 12);
                char type = (char) header[156];
                byte[] content = new byte[(int) size];
                Assert.assertTrue(file + " is truncated", readFully(is, content));
                long padding = (512 - size % 512) % 512;
                while (padding > 0) {
                    padding -= is.skip(padding);
                }
                if (type == 'L') {
                    longName = new String(content, StandardCharsets.UTF_8).replace("\0", "");
                    continue;
                }
                if (longName != null) {
                    name = longName;
                    longName = null;
                } else if (!prefix.isEmpty()) {
                    name = prefix + "/" + name;
                }
                if (type == '0' || type == 0) {
                    String stripped = stripTopLevel(name);
                    entries.put(stripped, new ArchiveEntry(stripped, mode, content));
                }
            }
        }
        return entries;
    }


    private static boolean readFully(InputStream is, byte[] buf) throws IOException {
        int pos = 0;
        while (pos < buf.length) {
            int read = is.read(buf, pos, buf.length - pos);
            if (read < 0) {
                return false;
            }
            pos += read;
        }
        return true;
    }


    private static String readString(byte[] b, int offset, int length) {
        int end = offset;
        while (end < offset + length && b[end] != 0) {
            end++;
        }
        return new String(b, offset, end - offset, StandardCharsets.UTF_8);
    }


    private static long readOctal(byte[] b, int offset, int length) {
        String s = readString(b, offset, length).trim();
        return s.isEmpty() ? 0 : Long.parseLong(s, 8);
    }
}
