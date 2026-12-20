# Third Party Licenses (Server Bundles)

This document records license information for third-party software
redistributed under `bundles/`. Each section corresponds to one bundle
directory and lists the upstream project, the version pinned in
`build.properties`, the primary license, and the licenses of the JARs
shipped under `lib/`.

When a single OSGi bundle re-exports multiple JAR files, every JAR is
listed individually. JARs declared in `bin.excludes` are kept in the
source tree for development convenience but are **not** included in the
distributed OSGi bundle; they are noted as such.

Full license texts are available from the upstream projects linked
below. Where a JAR's NOTICE file applies, refer to the upstream
distribution for attribution requirements.

---

## bundles/graphql-java

- **Upstream project:** [graphql-java](https://www.graphql-java.com/) 26.2
- **Primary license:** MIT License
- **Upstream LICENSE / NOTICE:**
  - <https://github.com/graphql-java/graphql-java/blob/master/LICENSE.md>

This bundle re-exports graphql-java together with its three runtime
dependencies. graphql-java relocates ANTLR and Guava into its own jar
(`graphql.org.antlr.v4.runtime`, `graphql.com.google.common`), so no
separate jars are shipped for those. The relocated Guava copy in 26.2 is
33.8.0, which is not affected by CVE-2026-102554, so the upstream JAR is
shipped unmodified.

| JAR | Project | License |
| --- | --- | --- |
| `graphql-java-26.2.jar` | [graphql-java](https://github.com/graphql-java/graphql-java) | MIT License |
| `java-dataloader-6.0.0.jar` | [java-dataloader](https://github.com/graphql-java/java-dataloader) | Apache License 2.0 |
| `jspecify-1.0.0.jar` | [JSpecify](https://jspecify.dev/) | Apache License 2.0 |
| `reactive-streams-1.0.3.jar` | [Reactive Streams](https://github.com/reactive-streams/reactive-streams-jvm) | MIT-0 |

---

## bundles/org.apache.camel

- **Upstream project:** [Apache Camel](https://camel.apache.org/) 4.22.3
- **Primary license:** Apache License 2.0
- **Upstream LICENSE / NOTICE:**
  - <https://github.com/apache/camel/blob/main/LICENSE.txt>
  - <https://github.com/apache/camel/blob/main/NOTICE.txt>

| JAR | Project | License |
| --- | --- | --- |
| `camel-api-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-base-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-base-engine-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-bean-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-browse-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-cluster-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-controlbus-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-core-engine-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-core-languages-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-core-model-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-core-processor-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-core-reifier-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-dataformat-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-dataset-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-direct-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-dsl-support-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-file-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-health-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-java-joor-dsl-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-joor-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-jsonpath-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-language-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-log-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-management-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-management-api-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-mock-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-ref-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-rest-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-saga-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-scheduler-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-seda-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-stub-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-support-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-timer-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-util-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-util-json-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-validator-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-xml-io-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-xml-io-dsl-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-xml-io-util-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-xml-jaxp-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-xml-jaxp-util-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-xpath-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-xslt-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-yaml-dsl-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-yaml-dsl-common-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `camel-yaml-dsl-deserializers-4.22.3.jar` | Apache Camel | Apache License 2.0 |
| `accessors-smart-2.6.0.jar` | [Netplex json-smart](https://github.com/netplex/json-smart-v2) | Apache License 2.0 |
| `asm-9.7.1.jar` | [OW2 ASM](https://asm.ow2.io/) | BSD 3-Clause |
| `jackson-annotations-2.22.jar` | [FasterXML Jackson](https://github.com/FasterXML/jackson) | Apache License 2.0 |
| `jackson-core-2.22.3.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-databind-2.22.3.jar` | FasterXML Jackson | Apache License 2.0 |
| `jakarta.activation-api-2.1.4.jar` | [Jakarta Activation](https://github.com/jakartaee/jaf-api) | Eclipse Distribution License 1.0 (BSD 3-Clause) |
| `jakarta.xml.bind-api-4.0.5.jar` | [Jakarta XML Binding](https://github.com/jakartaee/jaxb-api) | Eclipse Distribution License 1.0 (BSD 3-Clause) |
| `joor-0.9.15.jar` | [jOOR](https://github.com/jOOQ/jOOR) | Apache License 2.0 |
| `json-path-3.0.0.jar` | [Jayway JsonPath](https://github.com/json-path/JsonPath) | Apache License 2.0 |
| `json-smart-2.6.0.jar` | Netplex json-smart | Apache License 2.0 |
| `snakeyaml-engine-3.0.1.jar` | [SnakeYAML Engine](https://bitbucket.org/snakeyaml/snakeyaml-engine) | Apache License 2.0 |

---

## bundles/org.apache.groovy

- **Upstream project:** [Apache Groovy](https://groovy.apache.org/) 6.0.1
- **Primary license:** Apache License 2.0
- **Upstream LICENSE / NOTICE:**
  - <https://github.com/apache/groovy/blob/master/LICENSE>
  - <https://github.com/apache/groovy/blob/master/NOTICE>

| JAR | Project | License |
| --- | --- | --- |
| `groovy-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-ant-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-astbuilder-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-callsite-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-cli-commons-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-cli-picocli-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-console-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-contracts-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-csv-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-datetime-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-dateutil-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-docgenerator-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-ginq-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-grape-ivy-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-grape-maven-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-groovydoc-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-groovysh-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-http-builder-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-jmx-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-json-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-jsr223-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-macro-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-macro-library-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-markdown-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-nio-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-reactor-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-rxjava-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-servlet-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-sql-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-swing-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-templates-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-test-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-test-junit5-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-test-junit6-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-testng-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-toml-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-typecheckers-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-xml-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy-yaml-6.0.1.jar` | Apache Groovy | Apache License 2.0 |
| `groovy.icns` | Apache Groovy (icon asset) | Apache License 2.0 |
| `ant-1.10.18.jar` | [Apache Ant](https://ant.apache.org/) | Apache License 2.0 |
| `ant-antlr-1.10.18.jar` | Apache Ant | Apache License 2.0 |
| `ant-junit-1.10.18.jar` | Apache Ant | Apache License 2.0 |
| `ant-launcher-1.10.18.jar` | Apache Ant | Apache License 2.0 |
| `commonmark-0.33.0.jar` | [commonmark-java](https://github.com/commonmark/commonmark-java) | BSD 2-Clause |
| `commons-cli-1.11.0.jar` | [Apache Commons CLI](https://commons.apache.org/proper/commons-cli/) | Apache License 2.0 |
| `commons-codec-1.23.0.jar` | [Apache Commons Codec](https://commons.apache.org/proper/commons-codec/) | Apache License 2.0 |
| `error_prone_annotations-2.50.0.jar` | [Error Prone](https://errorprone.info/) | Apache License 2.0 |
| `flatlaf-3.8.jar` | [FlatLaf](https://www.formdev.com/flatlaf/) | Apache License 2.0 |
| `flatlaf-extras-3.8.jar` | FlatLaf | Apache License 2.0 |
| `gson-2.15.0.jar` | [Gson](https://github.com/google/gson) | Apache License 2.0 |
| `hamcrest-core-1.3.jar` | [Hamcrest](https://hamcrest.org/) | BSD 3-Clause |
| `httpclient-4.5.14.jar` | [Apache HttpComponents](https://hc.apache.org/) | Apache License 2.0 |
| `httpcore-4.4.16.jar` | Apache HttpComponents | Apache License 2.0 |
| `ivy-2.6.0.jar` | [Apache Ivy](https://ant.apache.org/ivy/) | Apache License 2.0 |
| `jackson-annotations-2.23.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-core-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-databind-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-dataformat-csv-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-dataformat-toml-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-dataformat-yaml-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-datatype-jsr310-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jansi-4.7.0.jar` | [Jansi](https://github.com/jline/jansi) | Apache License 2.0 |
| `javaparser-core-3.28.2.jar` | [JavaParser](https://github.com/javaparser/javaparser) | Dual: Apache License 2.0 / LGPL 3.0 |
| `javax.inject-1.jar` | [JSR 330 (javax.inject)](https://github.com/javax-inject/javax-inject) | Apache License 2.0 |
| `jcl-over-slf4j-2.0.20.jar` | [SLF4J](https://www.slf4j.org/) (Commons Logging bridge) | MIT License |
| `jcommander-1.83.jar` | [JCommander](https://jcommander.org/) | Apache License 2.0 |
| `jline-builtins-4.7.0.jar` | [JLine](https://github.com/jline/jline3) | BSD 3-Clause |
| `jline-console-4.7.0.jar` | JLine | BSD 3-Clause |
| `jline-console-ui-4.7.0.jar` | JLine | BSD 3-Clause |
| `jline-native-4.7.0.jar` | JLine | BSD 3-Clause |
| `jline-reader-4.7.0.jar` | JLine | BSD 3-Clause |
| `jline-shell-4.7.0.jar` | JLine | BSD 3-Clause |
| `jline-style-4.7.0.jar` | JLine | BSD 3-Clause |
| `jline-terminal-4.7.0.jar` | JLine | BSD 3-Clause |
| `jline-terminal-jni-4.7.0.jar` | JLine | BSD 3-Clause |
| `jna-5.19.1.jar` | [Java Native Access (JNA)](https://github.com/java-native-access/jna) | Dual: Apache License 2.0 / LGPL 2.1 (distributed under Apache License 2.0) |
| `jquery-3.7.1.jar` | [jQuery](https://jquery.com/) (bundled for groovydoc) | MIT License |
| `jspecify-1.0.1.jar` | [JSpecify](https://jspecify.dev/) | Apache License 2.0 |
| `jsvg-2.2.0.jar` | [JSVG](https://github.com/weisJ/jsvg) | MIT License |
| `junit-4.13.2.jar` | [JUnit 4](https://junit.org/junit4/) | Eclipse Public License 1.0 |
| `junit-jupiter-api-6.1.3.jar` | [JUnit](https://junit.org/) | Eclipse Public License 2.0 |
| `junit-jupiter-engine-6.1.3.jar` | JUnit | Eclipse Public License 2.0 |
| `junit-platform-commons-6.1.3.jar` | JUnit | Eclipse Public License 2.0 |
| `junit-platform-engine-6.1.3.jar` | JUnit | Eclipse Public License 2.0 |
| `junit-platform-launcher-6.1.3.jar` | JUnit | Eclipse Public License 2.0 |
| `maven-api-annotations-4.0.0-rc-7.jar` | [Apache Maven](https://maven.apache.org/) | Apache License 2.0 |
| `maven-api-core-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-api-di-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-api-metadata-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-api-model-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-api-plugin-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-api-settings-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-api-spi-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-api-toolchain-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-api-xml-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-artifact-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-builder-support-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-model-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-model-builder-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-repository-metadata-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-api-2.0.25.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-connector-basic-2.0.25.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-impl-2.0.25.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-named-locks-2.0.25.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-provider-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-spi-2.0.25.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-supplier-mvn4-2.0.25.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-transport-apache-2.0.25.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-transport-file-2.0.25.jar` | Apache Maven | Apache License 2.0 |
| `maven-resolver-util-2.0.25.jar` | Apache Maven | Apache License 2.0 |
| `maven-support-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `maven-xml-4.0.0-rc-7.jar` | Apache Maven | Apache License 2.0 |
| `mxparser-1.2.2.jar` | [MXParser](https://github.com/x-stream/mxparser) | Indiana University Extreme! Lab Software License 1.1.1 (BSD-style) |
| `opentest4j-1.3.0.jar` | [OpenTest4J](https://github.com/ota4j-team/opentest4j) | Apache License 2.0 |
| `org.abego.treelayout.core-1.0.3.jar` | [abego TreeLayout](http://treelayout.sourceforge.net/) | BSD 3-Clause |
| `plexus-interpolation-1.30.0.jar` | [Codehaus Plexus](https://codehaus-plexus.github.io/) | Apache License 2.0 |
| `plexus-utils-4.0.3.jar` | Codehaus Plexus | Apache License 2.0 |
| `plexus-xml-4.2.0.jar` | Codehaus Plexus | Apache License 2.0 |
| `reactive-streams-1.0.4.jar` | [Reactive Streams](https://www.reactive-streams.org/) | MIT No Attribution (MIT-0) |
| `reactor-core-3.9.0.jar` | [Project Reactor](https://projectreactor.io/) | Apache License 2.0 |
| `rxjava-3.1.12.jar` | [RxJava](https://github.com/ReactiveX/RxJava) | Apache License 2.0 |
| `snakeyaml-2.5.jar` | [SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml) | Apache License 2.0 |
| `stax2-api-4.3.0.jar` | [Stax2 API](https://github.com/FasterXML/stax2-api) | BSD 2-Clause |
| `testng-7.12.0.jar` | [TestNG](https://testng.org/) | Apache License 2.0 |
| `woodstox-core-7.2.2.jar` | [Woodstox](https://github.com/FasterXML/woodstox) | Apache License 2.0 |
| `xstream-1.4.21.jar` | [XStream](https://x-stream.github.io/) | BSD 3-Clause |

---

## bundles/org.apache.felix.http.jetty12

- **Upstream project:** [Apache Felix HTTP](https://felix.apache.org/documentation/subprojects/apache-felix-http-service.html) Jetty 12 2.0.12 (embeds [Eclipse Jetty](https://eclipse.dev/jetty/) 12.1.16, with its WebSocket support)
- **Primary license:** Apache License 2.0
- **Upstream LICENSE / NOTICE:**
  - <https://github.com/apache/felix-dev/blob/master/LICENSE>
  - <https://github.com/apache/felix-dev/blob/master/NOTICE>

| JAR | Project | License |
| --- | --- | --- |
| `lib/org.apache.felix.http.jetty12-2.0.12-with-jetty-websockets.jar` | Apache Felix HTTP Jetty 12 (unmodified, patched by `src/`, see below) | Apache License 2.0 (Felix); embedded Jetty under Apache License 2.0 / Eclipse Public License 2.0 |
| `compile-lib/jetty-ee11-websocket-jakarta-server-12.1.16.jar` | [Eclipse Jetty](https://eclipse.dev/jetty/) Jakarta WebSocket (compile only, not distributed) | Apache License 2.0 / Eclipse Public License 2.0 |

The bundle built from this directory embeds the unmodified upstream JAR
and puts patched builds of
`org.apache.felix.http.jetty.internal.JettyService`, `JettyConfig` and
`ForwardedRequestCustomizerFactory`, plus the new
`SessionStoreFactoryTracker` and `TrustedProxyCustomizer`, in front of it on
the `Bundle-ClassPath`, so that a `SessionDataStoreFactory` /
`SessionCacheFactory` registered as an OSGi service is handed to Jetty
before the server starts and forwarding headers count only from trusted
proxies, and a patched build of
`org.apache.felix.http.base.internal.dispatch.ServletRequestWrapper` (Apache
Felix HTTP base 6.0.6, a private package embedded in the same JAR), so that a
relative path given to `getRequestDispatcher` is resolved against the request
path as the Servlet specification requires. The manifest repeats the upstream headers and
carries `X-MintJams-Patch: session-store-factory, relative-request-dispatcher, trusted-proxies`. The patched sources and
the unmodified originals are in `src/` and `upstream/` of this directory
(see its README.md).

---

## bundles/org.apache.tika

- **Upstream project:** [Apache Tika](https://tika.apache.org/) 4.3.0
- **Primary license:** Apache License 2.0
- **Upstream LICENSE / NOTICE:**
  - <https://github.com/apache/tika/blob/main/LICENSE.txt>
  - <https://github.com/apache/tika/blob/main/NOTICE.txt>

Tika 4 no longer ships a single fat JAR. This bundle carries the
`tika-app-4.3.0.jar` launcher and every JAR of the `lib/` directory of the
`tika-app-4.3.0.zip` binary distribution, unmodified, in the order of the
launcher's `Class-Path`. The `plugins/` directory of the distribution (the
file-system fetcher for Tika Pipes) is not included. The `LICENSE` and
`NOTICE` files of that distribution are the authoritative attribution
list.

| JAR | Project | License |
| --- | --- | --- |
| `tika-app-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-async-cli-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-core-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-encoding-detector-html-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-encoding-detector-mojibuster-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-eval-core-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-handler-boilerpipe-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-http-jdk-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-image-processing-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-inference-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-langdetect-charsoup-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-langdetect-charsoup-core-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-ml-core-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-ml-junkdetect-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-apple-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-audiovideo-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-cad-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-code-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-crypto-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-datauri-commons-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-digest-commons-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-font-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-html-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-image-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-mail-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-microsoft-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-miscoffice-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-news-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-ocr-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-pdf-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-pkg-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-text-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-webarchive-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-xml-module-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-xmp-commons-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-parser-zip-commons-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-pipes-api-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-pipes-core-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-pipes-file-system-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-pipes-fork-parser-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-pipes-iterator-commons-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-pipes-reporter-commons-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-plugins-core-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-readability-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-serialization-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-vlm-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `tika-xmp-4.3.0.jar` | Apache Tika | Apache License 2.0 |
| `apache-mime4j-core-0.8.15.jar` | [Apache James Mime4j](https://james.apache.org/mime4j/) | Apache License 2.0 |
| `apache-mime4j-dom-0.8.15.jar` | Apache James Mime4j | Apache License 2.0 |
| `asm-9.11.1.jar` | [ASM](https://asm.ow2.io/) | BSD 3-Clause |
| `bcjmail-jdk18on-1.87.jar` | [Bouncy Castle](https://www.bouncycastle.org/) | Bouncy Castle License (MIT-style) |
| `bcpkix-jdk18on-1.87.jar` | Bouncy Castle | Bouncy Castle License (MIT-style) |
| `bcprov-jdk18on-1.87.jar` | Bouncy Castle | Bouncy Castle License (MIT-style) |
| `bcutil-jdk18on-1.87.jar` | Bouncy Castle | Bouncy Castle License (MIT-style) |
| `boilerpipe-1.1.0.jar` | [boilerpipe](https://github.com/kohlschutter/boilerpipe) | Apache License 2.0 |
| `commonmark-0.33.0.jar` | [commonmark-java](https://github.com/commonmark/commonmark-java) | BSD 2-Clause |
| `commonmark-ext-gfm-strikethrough-0.33.0.jar` | commonmark-java | BSD 2-Clause |
| `commonmark-ext-gfm-tables-0.33.0.jar` | commonmark-java | BSD 2-Clause |
| `commons-cli-1.11.0.jar` | [Apache Commons CLI](https://commons.apache.org/proper/commons-cli/) | Apache License 2.0 |
| `commons-codec-1.23.0.jar` | [Apache Commons Codec](https://commons.apache.org/proper/commons-codec/) | Apache License 2.0 |
| `commons-collections4-4.6.0.jar` | [Apache Commons Collections](https://commons.apache.org/proper/commons-collections/) | Apache License 2.0 |
| `commons-compress-1.28.0.jar` | [Apache Commons Compress](https://commons.apache.org/proper/commons-compress/) | Apache License 2.0 |
| `commons-csv-1.14.1.jar` | [Apache Commons CSV](https://commons.apache.org/proper/commons-csv/) | Apache License 2.0 |
| `commons-exec-1.6.0.jar` | [Apache Commons Exec](https://commons.apache.org/proper/commons-exec/) | Apache License 2.0 |
| `commons-io-2.22.0.jar` | [Apache Commons IO](https://commons.apache.org/proper/commons-io/) | Apache License 2.0 |
| `commons-lang3-3.22.0.jar` | [Apache Commons Lang](https://commons.apache.org/proper/commons-lang/) | Apache License 2.0 |
| `commons-logging-1.4.0.jar` | [Apache Commons Logging](https://commons.apache.org/proper/commons-logging/) | Apache License 2.0 |
| `commons-math3-3.6.1.jar` | [Apache Commons Math](https://commons.apache.org/proper/commons-math/) | Apache License 2.0 |
| `commons-secure-xml-1.1.1.jar` | Apache Commons Secure XML | Apache License 2.0 |
| `curvesapi-1.08.jar` | [curvesapi](https://github.com/virtuald/curvesapi) | BSD 3-Clause |
| `dd-plist-1.31.jar` | [dd-plist](https://github.com/3breadt/dd-plist) | MIT License |
| `dec-0.1.2.jar` | [Brotli decoder](https://github.com/google/brotli) | MIT License |
| `fontbox-3.0.8.jar` | [Apache PDFBox](https://pdfbox.apache.org/) | Apache License 2.0 |
| `jackcess-5.0.4.jar` | [Jackcess](https://jackcess.sourceforge.io/) | Apache License 2.0 |
| `jackcess-encrypt-5.0.2.jar` | Jackcess | Apache License 2.0 |
| `jackson-annotations-2.23.jar` | [FasterXML Jackson](https://github.com/FasterXML/jackson) | Apache License 2.0 |
| `jackson-core-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-databind-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-dataformat-smile-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jackson-datatype-jsr310-2.23.0.jar` | FasterXML Jackson | Apache License 2.0 |
| `jai-imageio-core-1.4.0.jar` | [JAI Image I/O core](https://github.com/jai-imageio/jai-imageio-core) | BSD 3-Clause (with nuclear disclaimer) |
| `java-libpst-0.9.3.jar` | [java-libpst](https://github.com/rjohnsondev/java-libpst) | Apache License 2.0 |
| `java-semver-0.10.2.jar` | [Java SemVer](https://github.com/zafarkhaja/jsemver) | MIT License |
| `jbig2-imageio-3.0.5.jar` | Apache PDFBox JBIG2 ImageIO | Apache License 2.0 |
| `jcl-over-slf4j-2.0.20.jar` | [SLF4J](https://www.slf4j.org/) (Commons Logging bridge) | Apache License 2.0 |
| `jdom2-2.0.6.1.jar` | [JDOM](http://www.jdom.org/) | JDOM License (BSD-style) |
| `jhighlight-2.0.0.jar` | [JHighlight](https://github.com/codelibs/jhighlight) | Dual: CDDL 1.0 / LGPL 2.1 or later |
| `jmatio-1.5.jar` | [JMatIO](https://github.com/diffplug/JMatIO) | BSD 3-Clause |
| `jsoup-1.24.1.jar` | [jsoup](https://jsoup.org/) | MIT License |
| `junrar-8.1.2.jar` | [JUnRAR](https://github.com/junrar/junrar) | UnRAR License |
| `jwarc-0.37.0.jar` | [jwarc](https://github.com/iipc/jwarc) | Apache License 2.0 |
| `log4j-api-2.26.1.jar` | [Apache Log4j](https://logging.apache.org/log4j/) | Apache License 2.0 |
| `log4j-core-2.26.1.jar` | Apache Log4j | Apache License 2.0 |
| `log4j-slf4j2-impl-2.26.1.jar` | Apache Log4j (SLF4J binding) | Apache License 2.0 |
| `metadata-extractor-2.22.0.jar` | [metadata-extractor](https://github.com/drewnoakes/metadata-extractor) | Apache License 2.0 |
| `parso-2.0.14.jar` | [Parso](https://github.com/epam/parso) | Apache License 2.0 |
| `pdfbox-3.0.8.jar` | Apache PDFBox | Apache License 2.0 |
| `pdfbox-io-3.0.8.jar` | Apache PDFBox | Apache License 2.0 |
| `pdfbox-tools-3.0.8.jar` | Apache PDFBox | Apache License 2.0 |
| `pf4j-3.16.1.jar` | [PF4J](https://pf4j.org/) | Apache License 2.0 |
| `picocli-4.7.7.jar` | [picocli](https://picocli.info/) | Apache License 2.0 |
| `poi-6.0.0.jar` | [Apache POI](https://poi.apache.org/) | Apache License 2.0 |
| `poi-ooxml-6.0.0.jar` | Apache POI | Apache License 2.0 |
| `poi-scratchpad-6.0.0.jar` | Apache POI | Apache License 2.0 |
| `rome-2.1.0.jar` | [ROME](https://github.com/rometools/rome) | Apache License 2.0 |
| `rome-utils-2.1.0.jar` | ROME | Apache License 2.0 |
| `slf4j-api-2.0.20.jar` | SLF4J | MIT License |
| `SparseBitSet-1.3.jar` | [SparseBitSet](https://github.com/brettwooldridge/SparseBitSet) | Apache License 2.0 |
| `vorbis-java-core-0.10.jar` | [Vorbis Java](https://github.com/Gagravarr/VorbisJava) | Apache License 2.0 |
| `xmlbeans-5.4.1.jar` | [Apache XMLBeans](https://xmlbeans.apache.org/) | Apache License 2.0 |
| `xmpcore-6.1.11.jar` | [Adobe XMP Core](https://github.com/adobe/XMP-Toolkit-SDK) | BSD 3-Clause |
| `xz-1.12.jar` | [XZ for Java](https://tukaani.org/xz/java.html) | 0BSD |

---

## bundles/org.mintjams.rt.cms.linux.x86_64

- **Upstream project (host bundle):** MintJams CMS native runtime support
  for Linux/x86_64 — first-party MintJams code (JNI bridge to V8).
- **Primary license:** Covered by the repository's top-level
  [`LICENSE`](../LICENSE).

This bundle ships compiled native shared objects under `native/linux/`.
`libnativeecma.so` is built from this project's own C++ source in
`native_src/` (see the bundle's
[`README.md`](org.mintjams.rt.cms.linux.x86_64/README.md) for build
instructions). The other `.so` files are produced from a Chromium / V8
component build (`is_component_build=true`) and are redistributed under
their respective upstream licenses.

| File | Upstream Project | License |
| --- | --- | --- |
| `libnativeecma.so` | MintJams JNI bridge for V8 (first-party) | Covered by the top-level [`LICENSE`](../LICENSE) |
| `libv8.so` | [Google V8 JavaScript Engine](https://v8.dev/) | BSD 3-Clause |
| `libv8_libplatform.so` | Google V8 (platform abstraction) | BSD 3-Clause |
| `libv8_libbase.so` | Google V8 (base library) | BSD 3-Clause |
| `libthird_party_abseil-cpp_absl.so` | [Abseil C++ Common Libraries](https://abseil.io/) (embedded by V8) | Apache License 2.0 |
| `libchrome_zlib.so` | [zlib](https://zlib.net/) (Chromium fork embedded by V8) | zlib License |
| `libc++.so` | [LLVM libc++](https://libcxx.llvm.org/) C++ standard library (shipped because V8 is built with `use_custom_libcxx=true`) | Apache License 2.0 with LLVM Exceptions |

- V8 license: <https://chromium.googlesource.com/v8/v8/+/refs/heads/main/LICENSE>
- Abseil license: <https://github.com/abseil/abseil-cpp/blob/master/LICENSE>
- zlib license: <https://zlib.net/zlib_license.html>
- libc++ (LLVM) license: <https://github.com/llvm/llvm-project/blob/main/libcxx/LICENSE.TXT>

Verbatim copies of these four upstream license texts are shipped
inside the bundle under
[`org.mintjams.rt.cms.linux.x86_64/native/linux/THIRD_PARTY_LICENSES/`](org.mintjams.rt.cms.linux.x86_64/native/linux/THIRD_PARTY_LICENSES/)
so the binary `.so` files travel together with their attribution
notices.

The exact V8 commit and the Abseil / zlib revisions pulled in by
`gclient sync` are recorded at build time per the build instructions in
the bundle's `README.md` (`V8_COMMIT.txt` and
`out/shared/args.used.txt`). Refer to the V8 source tree's top-level
`LICENSE` and `LICENSE.*` files for the authoritative attribution for
each transitively-embedded component.

---

## bundles/org.mintjams.rt.cms.linux.arm64

- **Upstream project (host bundle):** MintJams CMS native runtime support
  for Linux/arm64 (aarch64) — first-party MintJams code (JNI bridge to V8).
- **Primary license:** Covered by the repository's top-level
  [`LICENSE`](../LICENSE).

The arm64 counterpart of `org.mintjams.rt.cms.linux.x86_64`. It ships the same
native engine cross-compiled for arm64 under `native/linux/arm64/`. The C++
source and build scripts are **not** duplicated; they live in the x86_64 bundle
and are reused with `TARGET_ARCH=arm64` (see that bundle's `README.md`). The
shipped shared objects carry the same upstream licenses as the x86_64 build.

| File | Upstream Project | License |
| --- | --- | --- |
| `libnativeecma.so` | MintJams JNI bridge for V8 (first-party) | Covered by the top-level [`LICENSE`](../LICENSE) |
| `libv8.so` | [Google V8 JavaScript Engine](https://v8.dev/) | BSD 3-Clause |
| `libv8_libplatform.so` | Google V8 (platform abstraction) | BSD 3-Clause |
| `libv8_libbase.so` | Google V8 (base library) | BSD 3-Clause |
| `libthird_party_abseil-cpp_absl.so` | [Abseil C++ Common Libraries](https://abseil.io/) (embedded by V8) | Apache License 2.0 |
| `libchrome_zlib.so` | [zlib](https://zlib.net/) (Chromium fork embedded by V8) | zlib License |
| `libc++.so` | [LLVM libc++](https://libcxx.llvm.org/) C++ standard library (shipped because V8 is built with `use_custom_libcxx=true`) | Apache License 2.0 with LLVM Exceptions |

Verbatim copies of these upstream license texts are shipped inside the bundle
under
[`org.mintjams.rt.cms.linux.arm64/native/linux/THIRD_PARTY_LICENSES/`](org.mintjams.rt.cms.linux.arm64/native/linux/THIRD_PARTY_LICENSES/)
so the binary `.so` files travel together with their attribution notices. The
exact arm64 dependency set must be re-confirmed with `readelf -d` on the
arm64 binaries (it mirrors the x86_64 set in practice).

---

## bundles/org.mintjams.rt.searchindex

- **Upstream project (host bundle):** MintJams CMS full-text search
  index — first-party MintJams code.
- **Primary license:** Covered by the repository's top-level
  [`LICENSE`](../LICENSE).
- **Embedded upstream project:** [Apache Lucene](https://lucene.apache.org/) 10.6.1
  (Apache License 2.0)
- **Upstream LICENSE / NOTICE:**
  - <https://github.com/apache/lucene/blob/main/LICENSE.txt>
  - <https://github.com/apache/lucene/blob/main/NOTICE.txt>

This bundle embeds every module JAR of Apache Lucene 10.6.1 and their
runtime dependencies under `lib/`, unmodified. Each Lucene JAR carries the
full Lucene `LICENSE.txt` and `NOTICE.txt` under `META-INF/`, including the
notices of the dictionaries and data the analysis modules contain (for
example the IPADIC dictionary in `lucene-analysis-kuromoji` and the
mecab-ko-dic dictionary in `lucene-analysis-nori`).

| JAR | Project | License |
| --- | --- | --- |
| `lucene-analysis-common-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-analysis-icu-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-analysis-kuromoji-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-analysis-morfologik-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-analysis-nori-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-analysis-phonetic-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-analysis-smartcn-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-analysis-stempel-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-backward-codecs-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-benchmark-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-classification-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-codecs-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-core-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-demo-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-expressions-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-facet-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-grouping-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-highlighter-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-join-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-luke-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-memory-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-misc-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-monitor-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-queries-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-queryparser-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-replicator-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-sandbox-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-spatial-extras-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-spatial3d-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `lucene-suggest-10.6.1.jar` | Apache Lucene | Apache License 2.0 |
| `antlr4-runtime-4.13.2.jar` | [ANTLR](https://www.antlr.org/) (used by `lucene-expressions`) | BSD 3-Clause |
| `asm-9.6.jar` | [OW2 ASM](https://asm.ow2.io/) (used by `lucene-expressions`) | BSD 3-Clause |
| `asm-commons-9.6.jar` | OW2 ASM | BSD 3-Clause |
| `asm-tree-9.6.jar` | OW2 ASM | BSD 3-Clause |
| `commons-codec-1.17.2.jar` | [Apache Commons Codec](https://commons.apache.org/proper/commons-codec/) (used by `lucene-analysis-phonetic`) | Apache License 2.0 |
| `icu4j-77.1.jar` | [ICU4J](https://icu.unicode.org/) (used by `lucene-analysis-icu`) | Unicode License V3 |
| `morfologik-fsa-2.1.9.jar` | [Morfologik](https://github.com/morfologik/morfologik-stemming) (used by `lucene-analysis-morfologik`) | BSD 3-Clause |
| `morfologik-polish-2.1.9.jar` | Morfologik (Polish dictionary, PoliMorf) | BSD 2-Clause |
| `morfologik-stemming-2.1.9.jar` | Morfologik | BSD 3-Clause |
| `morfologik-ukrainian-search-4.9.1.jar` | [Ukrainian dictionary for Morfologik](https://github.com/brown-uk/dict_uk) | Apache License 2.0 |

---

## bundles/org.operaton.bpm

- **Upstream project:** [Operaton](https://operaton.org/) 2.2.3
- **Primary license:** Apache License 2.0
- **Upstream LICENSE / NOTICE:**
  - <https://github.com/operaton/operaton/blob/v2.2.3/LICENSE>
  - <https://github.com/operaton/operaton/blob/v2.2.3/NOTICE>

| JAR | Project | License |
| --- | --- | --- |
| `fastparse_2.13-3.1.1.jar` | [Fastparse](https://github.com/com-lihaoyi/fastparse) | MIT License |
| `feel-engine-1.22.1.jar` | [FEEL Scala](https://github.com/camunda/feel-scala) | Apache License 2.0 |
| `geny_2.13-1.1.0.jar` | [Geny](https://github.com/com-lihaoyi/geny) | MIT License |
| `jakarta.el-api-6.0.1.jar` | [Jakarta Expression Language](https://jakarta.ee/specifications/expression-language/) | Eclipse Public License 2.0 or GPL 2.0 with Classpath Exception |
| `java-uuid-generator-5.2.0.jar` | [Java UUID Generator](https://github.com/cowtowncoder/java-uuid-generator) | Apache License 2.0 |
| `joda-time-2.15.2.jar` | [Joda-Time](https://www.joda.org/joda-time/) | Apache License 2.0 |
| `mybatis-3.5.20.jar` | [MyBatis](https://mybatis.org/) (see below) | Apache License 2.0 |
| `operaton-bpmn-model-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-cmmn-model-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-commons-logging-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-commons-typed-values-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-commons-utils-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-dmn-model-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-engine-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-engine-dmn-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-engine-feel-api-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-engine-feel-juel-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-engine-feel-scala-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-juel-2.2.3.jar` | Operaton | Apache License 2.0 |
| `operaton-xml-model-2.2.3.jar` | Operaton | Apache License 2.0 |
| `sourcecode_2.13-0.4.0.jar` | [sourcecode](https://github.com/com-lihaoyi/sourcecode) | MIT License |

`mybatis-3.5.20.jar` is the upstream release, unchanged. MyBatis relocates
[OGNL](https://github.com/orphan-oss/ognl) 3.4.18 (Apache License 2.0)
into its own jar (`org.apache.ibatis.ognl`) and
[Javassist](https://www.javassist.org/) 3.33.0-GA (Mozilla Public License
1.1, GNU LGPL 2.1 or Apache License 2.0) as `org.apache.ibatis.javassist`.

---

## Notes

- License identifications above are based on the upstream project's
  declared license at the pinned version. Should an upstream relicense
  affect a future version bump, this document must be updated alongside
  `build.properties`.
- This file does not grant or modify any licenses; it is a record of the
  licenses under which each component is redistributed. The full text of
  each license, plus any required attribution notices, is shipped inside
  the respective JAR (typically under `META-INF/LICENSE` and
  `META-INF/NOTICE`).
- Bundles authored by MintJams Inc. (`org.mintjams.*`) and the
  pure-API bundle `slf4j-api-v2` are not covered here; they are governed
  by the repository's top-level `LICENSE`, or by the upstream SLF4J
  license respectively.
