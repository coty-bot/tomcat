/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.tomcat.buildutil.translate;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Assert;
import org.junit.Test;

/**
 * Checks that every message key used with a literal in the source code is present in the English resource bundle
 * that the code uses. A missing key is not detected by the compiler and, at runtime, the key or {@code null} is used
 * instead of the message.
 * <p>
 * The resource bundle is identified from the calls in the same source file to {@code StringManager.getManager(...)}
 * or {@code ResourceBundle.getBundle(...)}. A source file that uses a manager it does not create, for example one
 * inherited from a super class, is only checked for keys that are not present in any resource bundle.
 */
public class TestUsedKeys {

    private static final File SOURCE_ROOT = new File("java");

    /*
     * Calls with a literal key. The key may be on the next line. The names are those used for StringManager and
     * ResourceBundle instances in the source code.
     */
    private static final Pattern GET_STRING =
            Pattern.compile("\\b(?:sm|smClient|requestedSm|lStrings)\\.getString\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"\\s*([,)+])");

    private static final Pattern GET_MANAGER = Pattern.compile("StringManager\\.getManager\\(\\s*([^,)]+)");

    private static final Pattern GET_BUNDLE = Pattern.compile("\"([\\w.]+)\\.LocalStrings\"");

    private static final Pattern CLASS_LITERAL = Pattern.compile("^([A-Z]\\w*)\\.class\\b");

    private static final Pattern STRING_LITERAL = Pattern.compile("^\"([\\w.]+)\"$");

    private static final Pattern CONSTANTS_FIELD = Pattern.compile("^([A-Z]\\w*)\\.(?:Package|PACKAGE|PACKAGE_NAME)$");

    private static final Pattern PACKAGE_FIELD = Pattern.compile("^(?:PACKAGE|PACKAGE_NAME)$");

    private static final Pattern IMPORT = Pattern.compile("^import\\s+([\\w.]+)\\.([A-Z]\\w*)\\s*;", Pattern.MULTILINE);

    private final Map<String,Properties> bundles = new HashMap<>();


    @Test
    public void testUsedKeysArePresent() throws IOException {
        List<String> errors = new ArrayList<>();
        Set<String> allKeys = new LinkedHashSet<>();
        loadAllBundles(SOURCE_ROOT, allKeys);
        Assert.assertFalse("No resource bundles found in " + SOURCE_ROOT.getAbsolutePath(), bundles.isEmpty());

        int checked = checkDirectory(SOURCE_ROOT, allKeys, errors);
        // Guards against the patterns no longer matching the source code
        Assert.assertTrue("Only [" + checked + "] keys were checked", checked > 1000);

        Assert.assertTrue("Keys missing from the resource bundle used:\n" + String.join("\n", errors), errors.isEmpty());
    }


    private void loadAllBundles(File dir, Set<String> allKeys) throws IOException {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                loadAllBundles(file, allKeys);
            } else if (file.getName().equals(Constants.L10N_PREFIX + Constants.L10N_SUFFIX)) {
                Properties props = Utils.load(file);
                bundles.put(getPackage(dir), props);
                for (Object key : props.keySet()) {
                    allKeys.add((String) key);
                }
            }
        }
    }


    private int checkDirectory(File dir, Set<String> allKeys, List<String> errors) throws IOException {
        int checked = 0;
        File[] files = dir.listFiles();
        if (files == null) {
            return checked;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                checked += checkDirectory(file, allKeys, errors);
            } else if (file.getName().endsWith(".java")) {
                checked += checkFile(file, allKeys, errors);
            }
        }
        return checked;
    }


    private int checkFile(File file, Set<String> allKeys, List<String> errors) throws IOException {
        String source = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        String ownPackage = getPackage(file.getParentFile());
        Set<String> packages = getBundlePackages(source, ownPackage);

        int checked = 0;
        Matcher m = GET_STRING.matcher(source);
        while (m.find()) {
            if ("+".equals(m.group(2))) {
                // The key is built at runtime
                continue;
            }
            String key = m.group(1);
            checked++;
            boolean found;
            if (packages.isEmpty()) {
                // The bundle is not known
                found = allKeys.contains(key);
            } else {
                found = false;
                for (String pkg : packages) {
                    Properties props = bundles.get(pkg);
                    if (props != null && props.containsKey(key)) {
                        found = true;
                        break;
                    }
                }
            }
            if (!found) {
                errors.add(file.getPath() + ":" + getLine(source, m.start()) + " [" + key + "] not found in " +
                        (packages.isEmpty() ? "any resource bundle" : "the resource bundle of " + packages));
            }
        }
        return checked;
    }


    private static Set<String> getBundlePackages(String source, String ownPackage) {
        Map<String,String> imports = new HashMap<>();
        Matcher im = IMPORT.matcher(source);
        while (im.find()) {
            imports.put(im.group(2), im.group(1));
        }

        Set<String> packages = new LinkedHashSet<>();
        Matcher m = GET_MANAGER.matcher(source);
        while (m.find()) {
            String arg = m.group(1).trim();
            Matcher am;
            if ((am = CLASS_LITERAL.matcher(arg)).find() || (am = CONSTANTS_FIELD.matcher(arg)).find()) {
                packages.add(imports.getOrDefault(am.group(1), ownPackage));
            } else if ((am = STRING_LITERAL.matcher(arg)).find()) {
                packages.add(am.group(1));
            } else if (PACKAGE_FIELD.matcher(arg).find()) {
                packages.add(ownPackage);
            } else {
                // Not a form that can be resolved. Only check keys against all resource bundles.
                return new LinkedHashSet<>();
            }
        }
        Matcher bm = GET_BUNDLE.matcher(source);
        while (bm.find()) {
            packages.add(bm.group(1));
        }
        return packages;
    }


    private static String getPackage(File dir) {
        String path = SOURCE_ROOT.toPath().relativize(dir.toPath()).toString();
        return path.replace(File.separatorChar, '.');
    }


    private static int getLine(String source, int offset) {
        int line = 1;
        for (int i = 0; i < offset; i++) {
            if (source.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }
}
