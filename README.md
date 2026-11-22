# wizlit-spring-boot-starter

> 🎯 **목적**: 위즐릿(Wizlit) 전사 백엔드 마이크로서비스(Spring WebFlux & Spring MVC) 공통 IETF RFC 9457 `ProblemDetail` 표준 예외 처리, Crockford Base32 단축 추적 코드(`ERR-XXXXXX`) Fall-through 채번, Reactor Context ⇄ SLF4J MDC 양방향 전파 및 Logstash JSON 비동기 로깅을 제공하는 경량 Custom Starter.  
> 🧭 **단일 원천(SSOT)**: [`/references/runbooks/ERROR_HANDLING_AND_TRACING.md`](/references/runbooks/ERROR_HANDLING_AND_TRACING.md) 2.3절

---

## 1. 아키텍처 불변 원칙 (Starter Red Lines)

1. **비즈니스 도메인 비침투**: 본 Starter에는 특정 마이크로서비스의 비즈니스 DTO나 전역 에러 Enum을 탑재하지 않으며, 오직 `WizlitErrorCode` 인터페이스와 `WizlitBusinessException` 추상 컨테이너만 제공.
2. **웹 엔진 클래스패스 오염 격리 (`compileOnly` / `provided` + `optional`)**: `spring-boot-starter-web`과 `spring-boot-starter-webflux`를 모두 선택적 컴파일 의존성으로 격리하고 `@ConditionalOnWebApplication` 및 `@ConditionalOnClass`로 분기하여, WebFlux 전용 서비스(`path-spring-backend`, `file-service`)와 Servlet MVC 전용 서비스(`auth-service`) 양쪽에서 클래스패스 충돌 없이 즉시 동작 보장.
3. **Non-Blocking & ReDoS 방어 로깅**: `wizlit-logback-include.xml`은 Spring Boot 3.4.3 네이티브 `org.springframework.boot.logging.logback.StructuredLogEncoder`(`<format>logstash</format>`, `<charset>UTF-8</charset>`)를 `LayoutWrappingEncoder` 없이 `<encoder>`에 직접 선언하여 `CONSOLE_JSON`과 `ASYNC_CONSOLE`(`AsyncAppender`, `neverBlock=true`, `queueSize=2048`, `includeCallerData=false`)를 제공하며, `ProblemDetailFactory` 내 4KB 메시지 절삭 및 사전 컴파일 정규식으로 JWT/시크릿을 마스킹.

---

## 2. 디렉토리 및 컴포넌트 라우팅 표

| 경로 | 핵심 역할 |
| :--- | :--- |
| `src/main/java/com/wizlit/starter/constant/WizlitTraceConstants.java` | HTTP/Kafka 헤더 상수(`X-Wizlit-Request-Id`, `X-Trace-Id`, `X-User-Id` 등) 및 MDC/Reactor Context 키 상수(`traceId`, `errorCode`, `httpStatus`, `rootCauseClass`, `errorLocation` 등) 정의 |
| `src/main/java/com/wizlit/starter/error/WizlitErrorCode.java` | 각 마이크로서비스 도메인 에러 Enum이 구현할 표준 인터페이스 (`code`, `status`, `title`, `defaultDetail`) |
| `src/main/java/com/wizlit/starter/error/WizlitBusinessException.java` | `WizlitErrorCode`를 보유하는 비즈니스 런타임 예외 |
| `src/main/java/com/wizlit/starter/error/ErrorTraceIdGenerator.java` | Crockford Base32 6자리 온디맨드 단축 에러 코드(`ERR-XXXXXX`) 생성기 |
| `src/main/java/com/wizlit/starter/error/DownstreamProblemException.java` | 백엔드 간(A ➔ B) 호출 실패 시 발원지 서비스·상태코드·원본 상세·`existingTraceId`를 보존하는 래퍼 예외 |
| `src/main/java/com/wizlit/starter/error/ProblemDetailFactory.java` | Fall-through `traceId`·도메인 `errorCode`·`httpStatus`·`rootCauseClass` MDC 바인딩, 5xx `WizlitBusinessException` 스택트레이스 로깅 및 원인 마스킹, `Validator` 래퍼 프레임 스킵(`errorLocation`), `BindException`/`BindingResult`·`HttpMessageNotReadableException`/`DecodingException`/`TypeMismatchException`(400 매핑, `ConversionNotSupportedException` 500 유지)·`DownstreamProblemException`·Spring 6 `ErrorResponse` 처리 및 `try-finally` MDC 클렌징 |
| `src/main/java/com/wizlit/starter/filter/ReactiveMdcInboundFilter.java` | WebFlux 환경 인바운드 헤더 추출 및 Reactor Context(`wizlit.mdc`) 바인딩 필터 |
| `src/main/java/com/wizlit/starter/filter/ServletMdcInboundFilter.java` | Servlet MVC 환경 인바운드 헤더 추출 및 SLF4J MDC 바인딩·클렌징 필터 |
| `src/main/java/com/wizlit/starter/context/MdcThreadLocalAccessor.java` | Micrometer `context-propagation` 기반 Reactor Context ⇄ SLF4J MDC 방어적 복사 동기화 액세서 |
| `src/main/java/com/wizlit/starter/error/WizlitWebClientFilter.java` | WebClient IPC 호출 시 트레이스 헤더 자동 전파 및 다운스트림 에러/타임아웃 `DownstreamProblemException` 변환 필터 |
| `src/main/java/com/wizlit/starter/error/ReactiveGlobalExceptionHandler.java` | WebFlux 전역 `@RestControllerAdvice` 예외 핸들러 |
| `src/main/java/com/wizlit/starter/error/ServletGlobalExceptionHandler.java` | Servlet MVC 전역 `@RestControllerAdvice` 예외 핸들러 |
| `src/main/java/com/wizlit/starter/config/WizlitStarterAutoConfiguration.java` | Spring Boot 3 AutoConfiguration 자동 빈 등록, `WebClientCustomizer` 기반 `WizlitWebClientFilter` 자동 주입 및 Reactor 자동 컨텍스트 전파 활성화 |
| `src/main/resources/wizlit-logback-include.xml` | `org.springframework.boot.logging.logback.StructuredLogEncoder`(`logstash`, `UTF-8`, `LayoutWrappingEncoder` 미사용) 직접 `<encoder>` 선언 기반 `CONSOLE_JSON` + `ASYNC_CONSOLE`(`neverBlock=true`, `queueSize=2048`) 표준 로깅 include 파일 |
| `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` | Spring Boot 3 AutoConfiguration 등록 파일 |
| `src/main/resources/META-INF/services/io.micrometer.context.ThreadLocalAccessor` | Micrometer `ThreadLocalAccessor` SPI 등록 파일 |
| `src/test/java/com/wizlit/starter/WizlitStarterTest.java` | Starter 핵심 AutoConfiguration·MDC·WebClient·예외 처리 테스트 스위트 |
| `src/test/java/com/wizlit/starter/ProblemDetailClientInputTest.java` | Spring 6 400 클라이언트 입력 예외(`HttpMessageNotReadableException`, `TypeMismatchException`, `DecodingException`, `ServerWebInputException`) 및 WebFlux/Servlet 클래스로더 격리 단위 테스트 |
| `pom.xml`, `mvnw`, `mvnw.cmd` | Spring Boot 3.4.3 · Java 17 Maven 빌드 및 로컬 `~/.m2`·JitPack(`com.github.Wizlit-Inc`) 발행 정의/래퍼 |
| `jitpack.yml` | JitPack OpenJDK 17 및 `./mvnw -B clean install -DskipTests` 강제 지정 설정 (`build.gradle` 우선순위 오버라이드) |
| `.github/workflows/publish.yml` | Git Tag(`v*`)·`workflow_dispatch` 기반 인라인 버전 검증(`versions:set`), 테스트 및 정식 릴리즈 자동 생성 워크플로우 |
| `build.gradle`, `settings.gradle`, `gradlew`, `gradlew.bat` | Gradle Java Library · `maven-publish` 보조 정의/래퍼 (`gradle/wrapper/gradle-wrapper.jar` 미포함) |

---

## 3. 빌드, Maven 발행(로컬 `~/.m2` · JitPack 무인증 Public) 및 호스트 서비스 로깅 연동

### 3.1 빌드 및 로컬 Maven(`~/.m2`) 발행
- **Maven Wrapper (Windows 표준 실행)**:
  ```powershell
  ./mvnw.cmd clean test install
  ```
  - Unix/macOS 셸 환경: `./mvnw clean test install`
  - 저장소 내 `pom.xml`/`mvnw`/`mvnw.cmd`와 `build.gradle`/`gradlew`/`gradlew.bat`가 모두 존재하나, 현재 `gradle/wrapper/gradle-wrapper.jar` 미포함 및 `.mvn/wrapper/maven-wrapper.properties`·`target/` 산출물 기준으로 Maven Wrapper 빌드·발행 운용.
- 로컬 발행 아티팩트 좌표: `com.github.Wizlit-Inc:wizlit-spring-boot-starter:0.1.0` (`~/.m2/repository/com/github/Wizlit-Inc/wizlit-spring-boot-starter/0.1.0/`, Java 패키지 `com.wizlit.starter.*` 무변경)

### 3.2 JitPack 무인증 원격 발행 (Git Tag 기반 `dev` + `main` 2브랜치)
- **원격 좌표 및 레지스트리**: `com.github.Wizlit-Inc:wizlit-spring-boot-starter` (`https://jitpack.io`, `Wizlit-Inc/wizlit-spring-boot-starter` Public GitHub 저장소 기반 무인증 자동 빌드)
- **브랜치 모델**: `dev`(개발/프리릴리즈) + `main`(상용 정식) 2브랜치 유지 (`staging` 브랜치 미사용, [`/references/runbooks/VERSIONING.md`](/references/runbooks/VERSIONING.md) 2.1.1절 준수).
- **스테이징 프리릴리즈 (`vX.Y.Z-staging.N`) / 정식 릴리즈 (`vX.Y.Z`)**:
  - `dev` 커밋에서 `git tag vX.Y.Z-staging.N && git push origin vX.Y.Z-staging.N` 푸시 시 `.github/workflows/publish.yml`이 `./mvnw -B test` 검증을 수행하고 JitPack이 해당 태그를 자동 빌드·서빙함 (`main` 정식 `vX.Y.Z` 태그 시 GitHub Release 추가 생성).
  - `jitpack.yml`이 `jdk: openjdk17` 및 `install: ./mvnw -B clean install -DskipTests`를 명시하여 저장소 내 `build.gradle` 존재 시에도 Maven Wrapper 빌드를 강제함.
- **소비자 연동 및 로컬 Docker BuildKit 시드(`m2_seed`)**:
  - 백엔드 `pom.xml`에 `<repository><id>jitpack.io</id><url>https://jitpack.io</url></repository>` 선언만으로 PAT/토큰 없이 다운로드 가능.
  - 미푸시/미태그 로컬 변경사항 Docker 검증 시에는 백엔드 `Dockerfile`의 BuildKit 시크릿(`id=m2_seed`, `/tmp/m2_seed.tar`)으로 호스트 `~/.m2` 아티팩트를 빌드 스테이지에 선행 주입함.

### 3.3 호스트 하이브리드 모드 서비스 `logback-spring.xml` 연동 (`FILE_JSON` ➔ `target/wizlit-json.log`)
- `wizlit-logback-include.xml`은 콘솔 출력(`CONSOLE_JSON`, `ASYNC_CONSOLE`)만 포함하므로, 호스트 하이브리드 모드(`scripts/start-all.ps1`)에서 Promtail(`job="host-backends"`, `/var/log/wizlit-repos/*/target/wizlit-json.log`) 수집을 위해 각 서비스 `src/main/resources/logback-spring.xml`에 `FILE_JSON`(`target/wizlit-json.log`) + `ASYNC_FILE`(`neverBlock=true`) 이중 출력 추가 필수.
- **Encoder 선언 주의**: `LayoutWrappingEncoder` 및 존재하지 않는 `org.springframework.boot.logging.structured.StructuredLogEncoder` `<layout>` 래핑을 금지하며, 반드시 `org.springframework.boot.logging.logback.StructuredLogEncoder`를 `<encoder>`에 직접 지정. 또한 `application.properties` 내 기존 `logging.pattern.console` 설정 제거 필수.
  ```xml
  <?xml version="1.0" encoding="UTF-8"?>
  <configuration>
      <include resource="wizlit-logback-include.xml"/>

      <appender name="FILE_JSON" class="ch.qos.logback.core.rolling.RollingFileAppender">
          <file>target/wizlit-json.log</file>
          <rollingPolicy class="ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy">
              <fileNamePattern>target/wizlit-json.%d{yyyy-MM-dd}.%i.log</fileNamePattern>
              <maxFileSize>50MB</maxFileSize>
              <maxHistory>7</maxHistory>
              <totalSizeCap>350MB</totalSizeCap>
          </rollingPolicy>
          <encoder class="org.springframework.boot.logging.logback.StructuredLogEncoder">
              <format>logstash</format>
              <charset>UTF-8</charset>
          </encoder>
      </appender>

      <appender name="ASYNC_FILE" class="ch.qos.logback.classic.AsyncAppender">
          <appender-ref ref="FILE_JSON"/>
          <queueSize>2048</queueSize>
          <neverBlock>true</neverBlock>
          <includeCallerData>false</includeCallerData>
      </appender>

      <root level="INFO">
          <appender-ref ref="ASYNC_CONSOLE"/>
          <appender-ref ref="ASYNC_FILE"/>
      </root>
  </configuration>
  ```
