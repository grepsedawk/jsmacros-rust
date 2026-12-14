// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.File;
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
    public void init(Core<?, ?> runner) {}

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
