# wizlit-spring-boot-starter

> 🎯 **목적**: 위즐릿(Wizlit) 전사 백엔드 마이크로서비스(Spring WebFlux & Spring MVC) 공통 IETF RFC 9457 `ProblemDetail` 표준 예외 처리, Crockford Base32 단축 추적 코드(`ERR-XXXXXX`) Fall-through 채번, Reactor Context ⇄ SLF4J MDC 양방향 전파 및 Logstash JSON 비동기 로깅을 제공하는 경량 Custom Starter.  
> 🧭 **단일 원천(SSOT)**: [`/references/runbooks/ERROR_HANDLING_AND_TRACING.md`](/references/runbooks/ERROR_HANDLING_AND_TRACING.md) 2.3절

---

## 1. 아키텍처 불변 원칙 (Starter Red Lines)

1. **비즈니스 도메인 비침투**: 본 Starter에는 특정 마이크로서비스의 비즈니스 DTO나 전역 에러 Enum을 탑재하지 않으며, 오직 `WizlitErrorCode` 인터페이스와 `WizlitBusinessException` 추상 컨테이너만 제공.
2. **웹 엔진 클래스패스 오염 격리 (`compileOnly` / `provided` + `optional`)**: `spring-boot-starter-web`과 `spring-boot-starter-webflux`를 모두 선택적 컴파일 의존성으로 격리하고 `@ConditionalOnWebApplication` 및 `@ConditionalOnClass`로 분기하여, WebFlux 전용 서비스(`path-spring-backend`, `file-service`)와 Servlet MVC 전용 서비스(`auth-service`) 양쪽에서 클래스패스 충돌 없이 즉시 동작 보장.
3. **Non-Blocking & ReDoS 방어 로깅**: `wizlit-logback-include.xml`을 통해 Spring Boot 3.4 네이티브 `StructuredLogEncoder`(`logstash`)와 `AsyncAppender`(`neverBlock=true`, `queueSize=2048`)를 제공하며, `ProblemDetailFactory` 내 4KB 메시지 절삭 및 사전 컴파일 정규식으로 JWT/시크릿을 마스킹.

---

## 2. 디렉토리 및 컴포넌트 라우팅 표

| 경로 | 핵심 역할 |
| :--- | :--- |
| `src/main/java/com/wizlit/starter/constant/WizlitTraceConstants.java` | HTTP/Kafka 헤더 상수(`X-Wizlit-Request-Id`, `X-Trace-Id`, `X-User-Id` 등) 및 MDC/Reactor Context 키 상수 정의 |
| `src/main/java/com/wizlit/starter/error/WizlitErrorCode.java` | 각 마이크로서비스 도메인 에러 Enum이 구현할 표준 인터페이스 (`code`, `status`, `title`, `defaultDetail`) |
| `src/main/java/com/wizlit/starter/error/WizlitBusinessException.java` | `WizlitErrorCode`를 보유하는 비즈니스 런타임 예외 |
| `src/main/java/com/wizlit/starter/error/ErrorTraceIdGenerator.java` | Crockford Base32 6자리 온디맨드 단축 에러 코드(`ERR-XXXXXX`) 생성기 |
| `src/main/java/com/wizlit/starter/error/DownstreamProblemException.java` | 백엔드 간(A ➔ B) 호출 실패 시 발원지 서비스·상태코드·원본 상세·`existingTraceId`를 보존하는 래퍼 예외 |
| `src/main/java/com/wizlit/starter/error/ProblemDetailFactory.java` | Fall-through `traceId` 결정, `BindException`/`BindingResult` 다형성 추출, `DownstreamProblemException` 502 치환, Spring 6 `ErrorResponse` 상태 보존, `com.wizlit.*` 최상단 에러 좌표(`errorLocation`) 추출, 민감정보 마스킹 및 `try-finally` MDC 클렌징 |
| `src/main/java/com/wizlit/starter/filter/ReactiveMdcInboundFilter.java` | WebFlux 환경 인바운드 헤더 추출 및 Reactor Context(`wizlit.mdc`) 바인딩 필터 |
| `src/main/java/com/wizlit/starter/filter/ServletMdcInboundFilter.java` | Servlet MVC 환경 인바운드 헤더 추출 및 SLF4J MDC 바인딩·클렌징 필터 |
| `src/main/java/com/wizlit/starter/context/MdcThreadLocalAccessor.java` | Micrometer `context-propagation` 기반 Reactor Context ⇄ SLF4J MDC 방어적 복사 동기화 액세서 |
| `src/main/java/com/wizlit/starter/error/WizlitWebClientFilter.java` | WebClient IPC 호출 시 트레이스 헤더 자동 전파 및 다운스트림 에러/타임아웃 `DownstreamProblemException` 변환 필터 |
| `src/main/java/com/wizlit/starter/error/ReactiveGlobalExceptionHandler.java` | WebFlux 전역 `@RestControllerAdvice` 예외 핸들러 |
| `src/main/java/com/wizlit/starter/error/ServletGlobalExceptionHandler.java` | Servlet MVC 전역 `@RestControllerAdvice` 예외 핸들러 |
| `src/main/java/com/wizlit/starter/config/WizlitStarterAutoConfiguration.java` | Spring Boot 3 AutoConfiguration 자동 빈 등록 및 Reactor 자동 컨텍스트 전파 활성화 |
| `src/main/resources/wizlit-logback-include.xml` | Logstash JSON 포맷 + `AsyncAppender(neverBlock=true)` 표준 로깅 include 파일 |

---

## 3. 빌드 및 로컬 Maven(`~/.m2`) 발행

- **Gradle Wrapper (권장 표준 인터페이스)**:
  ```bash
  ./gradlew test publishToMavenLocal --console=plain
  ```
- **Maven Wrapper 호환 실행**:
  ```bash
  ./mvnw clean test install
  ```
- 발행 아티팩트 좌표: `com.wizlit:wizlit-spring-boot-starter:0.1.0` (`~/.m2/repository/com/wizlit/wizlit-spring-boot-starter/0.1.0/`)
