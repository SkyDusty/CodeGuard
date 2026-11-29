#!/bin/sh
set -eu

mkdir -p /work/project
cp /input/pom.xml /work/project/pom.xml
cp -R /input/src /work/project/src
cp -R /opt/codeguard/m2 /work/m2
cd /work/project
# "$1" 是 Java 从已发现 testId 映射出的类名列表，不执行来自模型的命令。
status=0
mvn -B -o -N -s /opt/codeguard/settings.xml \
    -Dmaven.repo.local=/work/m2 "-Dtest=$1" \
    -Dsurefire.failIfNoSpecifiedTests=true -DfailIfNoTests=true \
    -Dmaven.test.skip=false -DskipTests=false test >&2 || status=$?
# tmpfs 在退出后消失，因此退出前把标准 XML 打包到 stdout；Maven 日志走 stderr。
if [ -d /work/project/target/surefire-reports ]; then
    tar -cf - -C /work/project/target/surefire-reports . || exit 125
fi
exit "$status"
