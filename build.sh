#!/bin/sh
# 編譯並跑全部測試。需要 JDK 17 以上，不需要任何套件。
set -e
cd "$(dirname "$0")"
rm -rf out testout && mkdir -p out testout
javac --release 17 -encoding UTF-8 -d out $(find src/main -name '*.java')
javac --release 17 -encoding UTF-8 -cp out -d testout $(find src/test -name '*.java')
java -Dfile.encoding=UTF-8 -cp out:testout com.kd80.TestRunner "${1:-fixtures}"
