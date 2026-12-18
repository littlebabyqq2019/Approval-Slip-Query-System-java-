FROM eclipse-temurin:8-jre-jammy

ENV LANG=C.UTF-8
ENV TZ=Asia/Shanghai
ENV JAVA_TOOL_OPTIONS="-Dfile.encoding=UTF-8 -Djava.awt.headless=true"

RUN mkdir -p /app/dist/lib /app/sync-classes
WORKDIR /app/dist

# 查询系统本体与依赖
COPY java-server/dist/approval-slip-server.jar /app/dist/
COPY java-server/dist/lib/ /app/dist/lib/
COPY java-server/dist/data/模板.docx /app/dist/data/
COPY java-server/dist/data/文件批办单.html /app/dist/data/
COPY java-server/data/1.lic /app/dist/1.lic

# 当年库缓存同步工具（H2 驱动 + 已编译 class）
COPY docker/h2-1.4.200.jar /app/h2-1.4.200.jar
COPY docker/sync-classes/ /app/sync-classes/
COPY docker/entrypoint-sync.sh /app/entrypoint-sync.sh
RUN chmod +x /app/entrypoint-sync.sh

# 默认启动查询系统；h2cache 容器用 entrypoint 覆盖为同步脚本
CMD ["java", "-cp", "approval-slip-server.jar:lib/*", "com.approvalslip.Main", "--port", "8080", "--data-dir", "/app/data", "--no-h2-tcp"]
