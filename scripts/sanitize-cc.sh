#!/bin/sh
# C compiler wrapper that adds AddressSanitizer and UndefinedBehaviorSanitizer.
# Usage: SAFE_CC="$PWD/scripts/sanitize-cc.sh" ASAN_OPTIONS=detect_leaks=0 mvn test -Dtest=NativeTests
exec "${SANITIZE_CC:-cc}" "$@" -g -fno-omit-frame-pointer -fsanitize=address,undefined -fno-sanitize-recover=all
