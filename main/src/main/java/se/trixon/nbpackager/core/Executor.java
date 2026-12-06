/*
 * Copyright 2024 Patrik Karlström <patrik@trixon.se>.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package se.trixon.nbpackager.core;

import java.awt.Color;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.model.ZipParameters;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.codec.digest.MessageDigestAlgorithms;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.RegExUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.netbeans.api.extexecution.ExecutionDescriptor;
import org.netbeans.api.extexecution.ExecutionService;
import org.netbeans.api.progress.ProgressHandle;
import org.openide.DialogDisplayer;
import org.openide.NotifyDescriptor;
import org.openide.awt.StatusDisplayer;
import org.openide.util.Cancellable;
import org.openide.util.Exceptions;
import org.openide.windows.FoldHandle;
import org.openide.windows.IOColorPrint;
import org.openide.windows.IOFolding;
import org.openide.windows.IOProvider;
import org.openide.windows.InputOutput;
import org.openide.windows.OutputEvent;
import se.trixon.almond.nbp.output.OutputAdapter;
import se.trixon.almond.nbp.output.OutputHelper;
import se.trixon.almond.nbp.output.OutputLineMode;
import se.trixon.almond.assets.dictionaries.Dict;
import se.trixon.nbpackager.Options;
import static se.trixon.nbpackager.Options.*;

/**
 *
 * @author Patrik Karlström <patrik@trixon.se>
 */
public class Executor implements Runnable {

    private String mContentDir;
    private Process mCurrentProcess;
    private File mDestDir;
    private final boolean mDryRun;
    private String mEmbeddedContentDir;
    private File mEmbeddedTempDir;
    private Thread mExecutorThread;
    private final InputOutput mInputOutput;
    private boolean mInterrupted;
    private File mLinuxTargetFile;
    private FoldHandle mMainFoldHandle;
    private final Options mOptions = Options.getInstance();
    private final OutputHelper mOutputHelper;
    private ProgressHandle mProgressHandle;
    private final StatusDisplayer mStatusDisplayer = StatusDisplayer.getDefault();
    private final Task mTask;
    private File mTempDir;
    private String mVersion;

    public Executor(Task task, boolean dryRun) {
        mTask = task;
        mDryRun = dryRun;
        mInputOutput = IOProvider.getDefault().getIO(mTask.getName(), false);
        mInputOutput.select();

        mOutputHelper = new OutputHelper(mTask.getName(), mInputOutput, mDryRun);
        mOutputHelper.reset();
    }

    @Override
    public void run() {
        var allowToCancel = (Cancellable) () -> {
            mExecutorThread.interrupt();
            mInterrupted = true;
            mProgressHandle.finish();
            ExecutorManager.getInstance().getExecutors().remove(mTask.getId());
            jobEnded(OutputLineMode.WARNING, Dict.CANCELED.toString());

            return true;
        };

        mProgressHandle = ProgressHandle.createHandle(mTask.getName(), allowToCancel);
        mProgressHandle.start();
        mProgressHandle.switchToIndeterminate();

        mExecutorThread = new Thread(() -> {
            mOutputHelper.start();
            mOutputHelper.printSectionHeader(OutputLineMode.INFO, Dict.START.toString(), Dict.TASK.toLower(), mTask.getName());
            mMainFoldHandle = IOFolding.startFold(mInputOutput, true);

            if (!mTask.isValid()) {
                mInputOutput.getErr().println(mTask.getValidationError());
                jobEnded(OutputLineMode.ERROR, Dict.INVALID_INPUT.toString());
                mInputOutput.getErr().println(String.format("\n\n%s", Dict.TASKS_FAILED.toString()));

                return;
            }

            try {
                mVersion = StringUtils.substringAfter(mTask.getBasename(), "-");
                mDestDir = new File(mTask.getDestDir(), FilenameUtils.getBaseName(mTask.getSourceFile().getName()));

                if (!mDryRun) {
                    if (!initTargetDirectory()) {
                        jobEnded(OutputLineMode.WARNING, Dict.CANCELED.toString());
                    }
                }

                if (!mInterrupted && mTask.isExecuteScriptPre() && mTask.getScriptPre() != null && mTask.getScriptPre().isFile()) {
                    mInputOutput.getOut().println("Run PRE execution script");
                    executeScript(null, null, mTask.getScriptPre());
                }

                if (!mInterrupted) {
                    mTempDir = Files.createTempDirectory("packager").toFile();
                    mContentDir = unzip(mTempDir, mTask.getSourceFile());
                }

                if (!mInterrupted && mTask.isExecuteEmbedding()) {
                    mEmbeddedTempDir = Files.createTempDirectory("packager_embedded").toFile();
                    mEmbeddedContentDir = unzip(mEmbeddedTempDir, mTask.getEmbeddedFile());
                }

                if (!mInterrupted && mTask.isExecuteEmbedding() && mTask.getEmbeddedFile() != null) {
                    if (!mDryRun) {
                        mergeEmbeddedToTemp();
                    }
                }

                if (!mInterrupted && mTask.isTargetAny()) {
                    createPackage("any");
                }

                if (!mInterrupted && mTask.isTargetLinux()) {
                    createPackage("linux-without-runtime");
                    createPackage("linux");

                    if (!mInterrupted && mTask.isTargetLinuxAppImage()) {
                        createPackageAppImage();
                    }

                    if (!mInterrupted && mTask.isTargetLinuxSnap()) {
                        createPackageSnap();
                    }
                }

                if (!mInterrupted && mTask.isTargetMac()) {
                    createPackage("mac");
                }

                if (!mInterrupted && mTask.isTargetWindows()) {
                    createPackage("windows");
                }

                if (!mInterrupted && mTask.isExecuteScriptPost() && mTask.getScriptPost() != null && mTask.getScriptPost().isFile()) {
                    mInputOutput.getOut().println("Run POST execution script");
                    executeScript(null, null, mTask.getScriptPost());
                }

                if (mTempDir != null) {
                    FileUtils.deleteDirectory(mTempDir);
                }

                if (mEmbeddedTempDir != null) {
                    FileUtils.deleteDirectory(mEmbeddedTempDir);
                }
            } catch (IOException e) {
                System.err.println(e);
            }

            if (!mInterrupted) {
                jobEnded(OutputLineMode.OK, Dict.DONE.toString());

                if (!mDryRun) {
                    mTask.setLastRun(System.currentTimeMillis());
                    StorageManager.save();
                }
            }

            mProgressHandle.finish();
            ExecutorManager.getInstance().getExecutors().remove(mTask.getId());
        }, "Executor");

        mExecutorThread.start();
    }

    private void copyJre(File jreDir, File targetDir, boolean updateJdkHome) throws IOException {
        if (jreDir == null) {
            mInputOutput.getOut().println("No jre specified.");
            return;
        }

        var jreName = jreDir.getName();
        if (updateJdkHome) {
            var etcDir = new File(targetDir, "etc");
            try (var stream = Files.newDirectoryStream(etcDir.toPath(), "*.{conf}"
            )) {
                for (var path : stream) {
                    var etcFile = path.toFile();
                    mInputOutput.getOut().println("set jdkhome in " + etcFile.getAbsolutePath());
                    if (!mDryRun) {
                        var etcContent = FileUtils.readFileToString(etcFile, "utf-8");
                        var key = Strings.CS.contains(etcContent, "netbeans_jdkhome") ? "netbeans_jdkhome" : "jdkhome";
                        FileUtils.write(etcFile, String.format("\n\n# Added by Packager\n%s=\"%s\"\n", key, jreName), "utf-8", true);
                    }
                }
            } catch (IOException e) {
                Exceptions.printStackTrace(e);
            }
        }

        var destDir = new File(targetDir, jreName);
        mInputOutput.getOut().println("copy jre to: " + destDir.getAbsolutePath());
        if (!mDryRun) {
            cp(jreDir, destDir, false);
        }
    }

    private void cp(File source, File dest, boolean contentOnly) {
        try {
            if (source.isFile()) {
                if (dest.isFile()) {
                    FileUtils.copyFile(source, dest, true);
                } else if (dest.isDirectory()) {
                    FileUtils.copyFileToDirectory(source, dest, true);
                }
            } else if (source.isDirectory()) {
                FileUtils.copyDirectory(source, dest, true);
            }
        } catch (IOException ex) {
            Exceptions.printStackTrace(ex);
        }
    }

    private void createChecksum(File file, String algorithm) throws IOException {
        var digestFile = new File(file.getAbsolutePath() + String.format(".%s", Strings.CS.remove(algorithm, "-").toLowerCase(Locale.getDefault())));
        mInputOutput.getOut().println("create checksum: " + digestFile.getAbsolutePath());
        if (!mDryRun) {
            var digest = new DigestUtils(algorithm).digestAsHex(file);
            FileUtils.writeStringToFile(digestFile, String.format("%s  %s", digest, file.getName()), Charset.defaultCharset());
        }
    }

    private void createChecksums(File file) throws IOException {
        if (mTask.isChecksumSha256()) {
            createChecksum(file, MessageDigestAlgorithms.SHA_256);
        }

        if (mTask.isChecksumSha512()) {
            createChecksum(file, MessageDigestAlgorithms.SHA_512);
        }
    }

    private void createPackage(String target) throws IOException {
        mInputOutput.getOut().println("\ncreate package: " + target);

        var targetDir = new File(mDestDir, target);

        mInputOutput.getOut().println("copy zip contents to: " + targetDir.getAbsolutePath());
        if (!mDryRun) {
            targetDir.mkdirs();
            cp(mTempDir, targetDir, true);
        }

        targetDir = new File(targetDir, mContentDir);

        if (mTask.isExecuteResources() && mTask.getResourceDir() != null && mTask.getResourceDir().isDirectory()) {
            mInputOutput.getOut().println("copy resources to: " + targetDir.getAbsolutePath());
            if (!mDryRun) {
                cp(new File(mTask.getResourceDir(), "any"), targetDir, true);
                if (!"any".equals(target)) {
                    cp(new File(mTask.getResourceDir(), target), targetDir, true);
                }
            }
        }

        boolean keepWindows = false;
        var ideLibs = new File(targetDir, "ide/modules/lib");
        var platformLibs = new File(targetDir, "platform/modules/lib");
        if (Strings.CI.startsWith(target, "linux") && mTask.isTargetLinux()) {
            if (Strings.CI.endsWith(target, "linux")) {
                copyJre(mTask.getJreLinux(), targetDir, true);
            }
            removeFileByExt(ideLibs, "dll");
            removeFileByExt(platformLibs, "dll", "dylib");
            removeFileByExt(new File(platformLibs, "amd64"), "dll", "dylib");
        } else if (target.equalsIgnoreCase("mac") && mTask.isTargetMac()) {
            copyJre(mTask.getJreMac(), targetDir, true);
            removeFileByExt(ideLibs, "dll");
            removeFileByExt(platformLibs, "dll", "so");
            removeFileByExt(new File(platformLibs, "amd64"), "dll", "so");
        } else if (target.equalsIgnoreCase("windows") && mTask.isTargetWindows()) {
            copyJre(mTask.getJreWindows(), targetDir, true);
            removeFileByExt(platformLibs, "dylib", "so");
            removeFileByExt(new File(platformLibs, "amd64"), "dylib", "so");
            keepWindows = true;
        }

        removeDirs(targetDir,
                "platform/modules/lib/aarch64",
                "platform/modules/lib/i386",
                "platform/modules/lib/riscv64",
                "platform/modules/lib/x86",
                "platform/modules/lib/x86_64"
        );

        if (!target.equalsIgnoreCase("any")) {
            removeBin(new File(targetDir, "bin"), keepWindows);
            removeBin(new File(targetDir, "platform/lib"), keepWindows);
        }

        var targetFile = new File(mDestDir, String.format("%s-%s.zip", mTask.getBasename(), target));
        var contentDir = mContentDir;
        if (Strings.CI.startsWith(target, "linux")) {
            mLinuxTargetFile = targetFile;
        } else if (target.equals("mac")) {
            var oldTargetDir = targetDir;
            targetDir = new File(targetDir.getPath() + ".app");
            FileUtils.moveDirectory(oldTargetDir, targetDir);
            contentDir += ".app";
        }

        mInputOutput.getOut().println("creating zip: " + targetFile.getAbsolutePath());
        var zipParameters = new ZipParameters();
        zipParameters.setIncludeRootFolder(false);
        zipParameters.setRootFolderNameInZip(contentDir);
        var zipFile = new ZipFile(targetFile);
        zipFile.addFolder(targetDir, zipParameters);

        createChecksums(targetFile);
    }

    private void createPackageAppImage() throws IOException {
        mInputOutput.getOut().println("\ncreate package: AppImage");
        mInputOutput.getOut().println("copy template to: " + mDestDir.getAbsolutePath());
        var templateName = mTask.getTemplateDirAppImage().getName();
        templateName = Strings.CS.replace(templateName, "__", String.format("-%s-", mVersion));
        var targetDir = new File(mDestDir, templateName);
        var targetFile = new File(mDestDir, Strings.CS.replace(templateName, "AppDir", "AppImage"));

        if (!mDryRun) {
            cp(mTask.getTemplateDirAppImage(), targetDir, false);
        }

        var usrDir = new File(targetDir, "usr");
        var libDir = new File(usrDir, "lib");
        var platformAppDir = new File(libDir, mContentDir);
        mInputOutput.getOut().println("copy zip contents to: " + platformAppDir.getAbsolutePath());
        if (!mDryRun) {
            cp(new File(mTempDir, mContentDir), platformAppDir, true);
        }

        removeBin(new File(platformAppDir, "bin"), false);
        copyJre(mTask.getJreLinux(), libDir, false);

        var environment = new HashMap<String, String>();
//        environment.put("ARCH", "x86_64");
        var command = new ArrayList<String>();
        command.add(mOptions.get(OPT_APP_IMAGE_TOOL, "NO_COMMAND_SPECIFIED_CHECK_YOUR_SETTINGS"));
        command.addAll(Arrays.asList(StringUtils.split(mOptions.get(OPT_APP_IMAGE_OPTIONS, ""))));

        command.add(targetDir.getAbsolutePath());
        command.add(targetFile.getAbsolutePath());
        execute(command, environment, null);

        createChecksums(targetFile);
        mInputOutput.getOut().println("\n%s ".formatted(Dict.OPEN.toString()));
        try {
            IOColorPrint.print(mInputOutput, targetFile.getAbsolutePath(), new OutputAdapter() {
                @Override
                public void outputLineAction(OutputEvent ev) {
                    new Thread(() -> executeScript(null, targetDir, targetFile)).start();
                }
            }, false, Color.MAGENTA);
        } catch (IOException ex) {
            Exceptions.printStackTrace(ex);
        }
    }

    private void createPackageSnap() throws IOException {
        mInputOutput.getOut().println("\ncreate package: Snap");
        mInputOutput.getOut().println("copy template to: " + mDestDir.getAbsolutePath());
        var templateName = mTask.getTemplateDirSnap().getName();
        var targetDir = new File(mDestDir, templateName);

        if (!mDryRun) {
            mInputOutput.getOut().println("copy zip contents to: " + targetDir.getAbsolutePath());
            cp(mTask.getTemplateDirSnap(), targetDir, false);
            cp(mLinuxTargetFile, targetDir, true);

            var preScriptFile = new File(targetDir, "exec_before");
            if (preScriptFile.isFile()) {
                mInputOutput.getOut().println("Run PRE SNAP execution script");
                executeScript(null, targetDir, preScriptFile);
            }

            var yamlFile = new File(targetDir, "snap/snapcraft.yaml");
            var yamlContent = FileUtils.readFileToString(yamlFile, "utf-8");
            yamlContent = RegExUtils.replaceFirst(yamlContent, "version: '.*'", "version: '%s'".formatted(mVersion));
            FileUtils.writeStringToFile(yamlFile, yamlContent, "utf-8");

            var environment = new HashMap<String, String>();
            var command = new ArrayList<String>();
            command.add("snapcraft");
            command.add("pack");
            command.addAll(Arrays.asList(StringUtils.split(mOptions.get(OPT_SNAP_OPTIONS, ""))));

            execute(command, environment, targetDir);

            var postScriptFile = new File(targetDir, "exec_after");
            if (postScriptFile.isFile()) {
                mInputOutput.getOut().println("Run POST SNAP execution script");
                executeScript(null, targetDir, postScriptFile);
            }
        }
    }

    private void execute(Map<String, String> environment, File workingDirectory, String... commands) {
        execute(new ArrayList<>(Arrays.asList(commands)), environment, workingDirectory);
    }

    private int execute(ArrayList<String> command, Map<String, String> environment, File workingDirectory) {
        var header = mDryRun ? "execute: (dry-run) " : "execute: ";

        mInputOutput.getOut().println(header + String.join(" ", command));

        if (mDryRun) {
            return 0;
        }

        var processBuilder = org.netbeans.api.extexecution.base.ProcessBuilder.getLocal();
        processBuilder.setExecutable(command.getFirst());
        if (command.size() > 1) {
            processBuilder.setArguments(command.subList(1, command.size()));
        }
        if (environment != null) {
            processBuilder.getEnvironment().values().putAll(environment);
        }
        if (workingDirectory != null) {
            processBuilder.setWorkingDirectory(workingDirectory.getAbsolutePath());
        }

        var descriptor = new ExecutionDescriptor()
                .frontWindow(true)
                .inputOutput(mInputOutput)
                .noReset(true)
                .errLineBased(true)
                .outLineBased(true)
                .showProgress(false);

        var service = ExecutionService.newService(
                processBuilder,
                descriptor,
                mTask.getName());

        var task = service.run();

        try {
            return task.get();
        } catch (InterruptedException ex) {
            task.cancel(true);
            mCurrentProcess.destroy();
            mInterrupted = true;
        } catch (ExecutionException ex) {
            task.cancel(true);
            mInputOutput.getErr().println(ex);
            Exceptions.printStackTrace(ex);
        }

        return -1;
    }

    private void executeScript(Map<String, String> environment, File workingDirectory, File script) {
        execute(environment, workingDirectory, script.getAbsolutePath());
    }

    private boolean initTargetDirectory() throws IOException {
        boolean result = true;

        if (!mDestDir.exists()) {
            FileUtils.forceMkdir(mDestDir);
        } else {
            NotifyDescriptor d = new NotifyDescriptor(
                    "Clear\n%s\nand continue?".formatted(mDestDir.getAbsolutePath()),
                    "Clear existing directory?",
                    NotifyDescriptor.OK_CANCEL_OPTION, // option type
                    NotifyDescriptor.INFORMATION_MESSAGE, // message type
                    null, // own buttons as Object[]
                    null); // initial value
            var retval = DialogDisplayer.getDefault().notify(d);
            result = retval == NotifyDescriptor.OK_OPTION;

            if (result) {
                FileUtils.deleteQuietly(mDestDir);
                FileUtils.forceMkdir(mDestDir);
            } else {
                mInterrupted = true;
            }
        }

        return result;
    }

    private void jobEnded(OutputLineMode outputLineMode, String action) {
        mProgressHandle.finish();
        mMainFoldHandle.silentFinish();
        mStatusDisplayer.setStatusText(action);
        mOutputHelper.printSummary(outputLineMode, action, Dict.TASK.toString());
        ExecutorManager.getInstance().getExecutors().remove(mTask.getId());
    }

    private void mergeEmbeddedToTemp() {
        mInputOutput.getOut().println("merge embedded application");
        var baseSourceDir = new File(mEmbeddedTempDir, mEmbeddedContentDir);
        var baseDestDir = new File(mTempDir, mContentDir);
        try (var stream = Files.list(Path.of(mEmbeddedTempDir.getAbsolutePath(), mEmbeddedContentDir))) {
            stream.map(p -> p.toFile())
                    .filter(f -> f.isDirectory())
                    .filter(f -> !Set.of("bin", "etc", "platform").contains(f.getName()))
                    .forEachOrdered(f -> {
                        var fileName = f.getName();
                        var destName = mEmbeddedContentDir.equalsIgnoreCase(fileName) ? fileName : "%s_%s".formatted(mEmbeddedContentDir, fileName);
                        cp(f, new File(baseDestDir, destName), false);
                    });
        } catch (IOException e) {
            Exceptions.printStackTrace(e);
        }

        List.of("bin", "etc").forEach(dir -> {
            var src = new File(baseSourceDir, dir);
            var dest = new File(baseDestDir, dir);
            cp(src, dest, true);
        });

        var clustersFile = new File(baseDestDir, "etc/%s.clusters".formatted(mEmbeddedContentDir));
        try {
            var clusters = FileUtils.readLines(clustersFile, StandardCharsets.UTF_8).stream()
                    .map(s -> {
                        if (Set.of("etc", "bin", "platform", mEmbeddedContentDir).contains(s)) {
                            return s;
                        } else {
                            return "%s_%s".formatted(mEmbeddedContentDir, s);
                        }
                    })
                    .toList();

            FileUtils.writeLines(clustersFile, clusters);
        } catch (IOException ex) {
            Exceptions.printStackTrace(ex);
        }
    }

    private void removeBin(File file) throws IOException {
        if (Strings.CI.endsWith(file.getName(), "jar")) {
            return;
        }
        mInputOutput.getOut().println("remove: " + file.getAbsolutePath());
        if (!mDryRun) {
            FileUtils.forceDelete(file);
        }
    }

    private void removeBin(File binDir, boolean keepWindows) throws IOException {
        if (mDryRun) {
            mInputOutput.getOut().println("remove non platform executable(s)");
        } else {
            for (var file : binDir.listFiles()) {
                var extension = FilenameUtils.getExtension(file.getName());
                boolean windowSpecificFile = Strings.CI.equalsAny(extension, "exe", "dll");

                if ((keepWindows && !windowSpecificFile) || (!keepWindows && windowSpecificFile)) {
                    removeBin(file);
                }

                if (file.exists() && windowSpecificFile && !Strings.CS.endsWithAny(file.getName().toLowerCase(Locale.ROOT), "64.dll", "64.exe")) {
                    removeBin(file);
                }
            }
        }
    }

    private void removeDirs(File startDir, String... dirsToRemove) {
        for (var subDir : dirsToRemove) {
            var dir = new File(startDir, subDir);
            if (dir.isDirectory()) {
                mInputOutput.getOut().println("removing dir : " + dir);
                FileUtils.deleteQuietly(dir);
            }
        }
    }

    private void removeFileByExt(File startDir, String... exts) {
        if (!startDir.isDirectory()) {
            return;
        }

        for (var file : startDir.listFiles()) {
            if (file.isFile() && Strings.CS.endsWithAny(file.getName().toLowerCase(Locale.ROOT), exts)) {
                mInputOutput.getOut().println("removing file : " + file);
                FileUtils.deleteQuietly(file);
            }
        }
    }

    private String unzip(File tempDir, File sourceFile) throws IOException {
        tempDir.deleteOnExit();
        mInputOutput.getOut().println("create temp dir: " + tempDir.getAbsolutePath());
        mInputOutput.getOut().println("unzip: " + sourceFile);

        if (!mDryRun) {
            new ZipFile(sourceFile).extractAll(tempDir.getAbsolutePath());
            return tempDir.list()[0];
        }

        return "NOT_AVAILABLE_IN_DRY_RUN";
    }

}
