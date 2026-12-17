// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.File;
import java.nio.file.Path;
import xyz.wagyourtail.jsmacros.core.Core;
import xyz.wagyourtail.jsmacros.core.extensions.LanguageExtension;
import xyz.wagyourtail.jsmacros.core.language.BaseLanguage;
import xyz.wagyourtail.jsmacros.core.language.BaseWrappedException;

public final class RustExtension implements LanguageExtension {
    private RustLanguage language;

    @Override
    public String getExtensionName() {
        return "rust";
    }

    @Override
    public void init(Core<?, ?> runner) {
        Path rustRoot = runner.config.configFolder.toPath().resolve("rust");
        Path macroFolder = runner.config.macroFolder.toPath();
        Thread.ofVirtual().name("jsmacros-rust-warmup").start(() -> {
            try {
                Path sdkDir = RustWorkspace.syncSdk(rustRoot);
                RustWorkspace.syncRustProject(sdkDir, macroFolder);
                RustRunner.ensureCachedSdkRlib(rustRoot);
            } catch (Throwable ignored) {
            }
        });
    }

    @Override
    public int getPriority() {
        return 0;
    }

    @Override
    public ExtMatch extensionMatch(File file) {
        return file.getName().endsWith(".rs") ? ExtMatch.MATCH : ExtMatch.NOT_MATCH;
    }

    @Override
    public String defaultFileExtension() {
        return "rs";
    }

    @Override
    public synchronized BaseLanguage<?, ?> getLanguage(Core<?, ?> runner) {
        if (language == null) language = new RustLanguage(this, runner);
        return language;
    }

    @Override
    public BaseWrappedException<?> wrapException(Throwable t) {
        return null;
    }

    @Override
    public boolean isGuestObject(Object o) {
        return false;
    }
}
