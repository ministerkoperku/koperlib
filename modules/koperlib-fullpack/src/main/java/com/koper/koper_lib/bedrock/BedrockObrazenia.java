package com.koper.koper_lib.bedrock;

import java.util.Locale;

final class BedrockObrazenia {
    private BedrockObrazenia() {}

    static String componentCause(String scriptCause) {
        // Script events use camelCase; behavior component filters use snake_case.
        return scriptCause.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }
}
