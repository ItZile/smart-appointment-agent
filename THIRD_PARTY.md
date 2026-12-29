# 第三方依赖与来源说明

本表来自 [Maven 配置](pom.xml) 和本地构建解析的直接依赖。许可名称取自对应版本的 POM，缺省时沿父 POM 查找。表中不含传递依赖、构建插件和容器内部组件。源码包未附带依赖 JAR 或容器镜像。

| Maven 构件 | 解析版本 | 范围 | POM 声明 |
| --- | --- | --- | --- |
| spring-boot-starter-web | 3.5.9 | compile | Apache License, Version 2.0 |
| spring-boot-starter-validation | 3.5.9 | compile | Apache License, Version 2.0 |
| spring-boot-starter-aop | 3.5.9 | compile | Apache License, Version 2.0 |
| spring-boot-starter-actuator | 3.5.9 | compile | Apache License, Version 2.0 |
| micrometer-registry-prometheus | 1.15.7 | compile | The Apache Software License, Version 2.0 |
| mybatis-plus-spring-boot3-starter | 3.5.17 | compile | Apache License, Version 2.0 |
| mybatis-plus-jsqlparser | 3.5.17 | compile | Apache License, Version 2.0 |
| mysql-connector-j | 9.5.0 | runtime | The GNU General Public License, v2 with Universal FOSS Exception, v1.0 |
| spring-boot-starter-cache | 3.5.9 | compile | Apache License, Version 2.0 |
| caffeine | 3.2.3 | compile | Apache License, Version 2.0 |
| spring-boot-starter-data-redis | 3.5.9 | compile | Apache License, Version 2.0 |
| commons-pool2 | 2.12.1 | compile | Apache-2.0 |
| spring-kafka | 3.3.11 | compile | Apache License, Version 2.0 |
| resilience4j-spring-boot3 | 2.4.0 | compile | Apache-2.0 |
| spring-ai-starter-model-openai | 1.0.9 | compile | Apache 2.0 |
| spring-ai-starter-vector-store-redis | 1.0.9 | compile | Apache 2.0 |
| spring-ai-advisors-vector-store | 1.0.9 | compile | Apache 2.0 |
| jjwt-api | 0.12.7 | compile | Apache-2.0 |
| jjwt-impl | 0.12.7 | runtime | Apache-2.0 |
| jjwt-jackson | 0.12.7 | runtime | Apache-2.0 |
| lombok | 1.18.42 | compile | The MIT License |
| springdoc-openapi-starter-webmvc-ui | 2.8.17 | compile | The Apache License, Version 2.0 |
| spring-boot-starter-test | 3.5.9 | test | Apache License, Version 2.0 |
| spring-kafka-test | 3.3.11 | test | Apache License, Version 2.0 |

[本地部署文件](docker/docker-compose.yml) 引用 MySQL、Redis Stack、Redis Insight、Apache Kafka 镜像。[测试工作流](.github/workflows/verify.yml) 另使用 MySQL 和 Redis。镜像、模型服务和第三方库各自适用其提供方的条款。

[演示脚本](scripts/demo/agent-demo.py) 使用固定输入和本地模拟工具调用。截图由该脚本生成的接口报告渲染，医生和排期来自 [初始化数据](src/main/resources/sql/schema.sql) 与 [演示排期](docker/demo-schedule.sql)。

本清单不为项目源码授予开源许可，也不证明所有源码的原创性。
