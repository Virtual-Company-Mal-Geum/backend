package com.malgeum.geo.service;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.malgeum.geo.domain.domain.order.entity.Order.DomainStatus;
import com.malgeum.geo.dto.ScrapedData;
import com.malgeum.geo.global.security.UnsafeUrlException;
import com.malgeum.geo.global.security.UrlSafetyValidator;
import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import com.microsoft.playwright.options.WaitUntilState;
import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import com.vladsch.flexmark.util.data.MutableDataSet;

import org.jsoup.Connection;
import org.jsoup.HttpStatusException;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class GeoScrapingService {


    /**
     * AI 서버에서 이용하는 이름들과 동일.
     **/
    private static final Set<String> DOCUMENT_TYPE_BY_JSONLD = Set.of(
            "newsarticle", "article", "blogposting", "course", "product");

    private static final Set<String> EDU_ORG_JSONLD_TYPES = Set.of(
            "educationalorganization", "school", "collegeoruniversity",
            "highschool", "middleschool", "elementaryschool", "preschool");

    private static final Pattern EDU_ORG_KEYWORDS = Pattern.compile("학원|어학원|아카데미|교습소|공부방|학습관");
    private static final Pattern COURSE_KEYWORDS = Pattern.compile("커리큘럼|수강 대상|강의 소개|course curriculum");

    /**
     * AI 서버(geo_gateway.py)의 하드 차단선과 동일. 300자 기준은 AI 서버가 붙이는 품질 경고일 뿐 재크롤 기준이 아니다.
     */
    private static final int HARD_BLOCK_MIN_CHARS = 50;
    private static final Pattern SHELL_PLACEHOLDER = Pattern.compile(
            "^(loading\\.*|please wait\\.*|잠시만\\s*기다려\\s*주세요\\.*|please enable javascript.*)$",
            Pattern.CASE_INSENSITIVE);

    private static final int MAX_REDIRECTS = 5;
    private static final Pattern HEAD_OPEN_TAG = Pattern.compile("<head(\\s[^>]*)?>", Pattern.CASE_INSENSITIVE);
    /**
     * 본문 텍스트 추출에 필요 없는 리소스는 받지 않는다(요청 수·노출면 축소)
     * <p>실제 소형 학원의 경우엔 이미지나 미디어에도 학원에 대한 광고어필 컨텐츠가 있어
     * 이를 추출해야한다.<br>
     * 허나, AI서버 자체 내에서 아직 이를 식별할 능력이 되지 않아 우선 차단한다.
     *
     */
    private static final Set<String> SKIPPED_RESOURCE_TYPES = Set.of("image", "media", "font");
    /**
     * Playwright Chromium 샌드박스. 기본값 false(Playwright 기본과 동일).
     * 컨테이너가 관리자(user namespace)를 허용하는 환경이면 GEO_SCRAPER_CHROMIUM_SANDBOX=true로 켠다.
     */
    private static final boolean CHROMIUM_SANDBOX =
            Boolean.parseBoolean(System.getenv().getOrDefault("GEO_SCRAPER_CHROMIUM_SANDBOX", "false"));

    private final UrlSafetyValidator urlSafetyValidator;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final FlexmarkHtmlConverter htmlToMarkdown = FlexmarkHtmlConverter.builder(
            new MutableDataSet().set(FlexmarkHtmlConverter.SETEXT_HEADINGS, false)).build();

    /**
     * 테스트용 생성자. 테스트에서 UrlSafetyValidator를 모킹하려고 만든 것이라 운영 코드에서는 사용하지 않는다.
     */
    public GeoScrapingService() {
        this(new UrlSafetyValidator());
    }

    GeoScrapingService(UrlSafetyValidator urlSafetyValidator) {
        this.urlSafetyValidator = urlSafetyValidator;
    }

    /**
     * 타겟 URL에서 HTML을 긁어와 AI 서버용 4필드(url/domain/html_text/json_ld) 원본 데이터를 만든다.
     *
     * @param url          프론트엔드로부터 입력받은 타겟 URL
     * @param domainStatus 프론트엔드로부터 입력받은 홈페이지의 도메인 종류
     * @return html_text가 라벨 형식으로 조립된 ScrapedData
     */
    public ScrapedData extractDataForAi(String url, DomainStatus domainStatus) {
        // 차단 대상 URL은 Jsoup과 Playwright 모두에게 넘기지 않도록 try 밖에서 먼저 검사한다.
        urlSafetyValidator.validate(url);
        //Jsoup 실행 (한 페이지 내의 html구조만 통으로 가져오는 Document 객체로 받아온다.)
        try {
            log.info("[Geo Scraping] Jsoup 스크래핑 시작 - URL: {}", url);
            Document doc = fetchStatically(url);
            String mainContent = toMarkDown(doc);
            if (isSufficientBody(mainContent)) {
                return buildScrapedData(url, domainStatus, doc, mainContent);
            }
            log.warn("[Geo Scraping] Jsoup 결과 본문이 부족(50자 미만 또는 shell)해 Playwright로 폴백 - URL: {}", url);
        } catch (UnsafeUrlException blocked) {
            // 리다이렉트가 내부망을 가리킨 경우. Playwright로 재시도하지 않는다.
            log.warn("[Geo Scraping] 차단된 리다이렉트 - URL: {}, 원인: {}", url, blocked.getMessage());
            throw blocked;
        } catch (Exception jsoupError) {
            // 리다이렉트 내부망 문제는 아니고 그 이외의 Jsoup 실패
            log.warn("[Geo Scraping] Jsoup 실패, Playwright로 폴백 - URL: {}, 원인: {}", url, jsoupError.getMessage());
        }
        // Jsoup 실패로 인한 Playwright 실행(Chromium 기반 브라우저를 띄워서 JS 렌더링까지 수행한 후 Document 객체로 받아온다.)
        // 이미지 파일 등 추가 타입의 추출필요 시, renderByPlaywright 내부 말미 코드 주석 부분 참고해 수정할것.
        try {
            Document doc = renderByPlaywright(url);
            String mainContent = toMarkDown(doc);
            if (!isSufficientBody(mainContent)) {
                throw new RuntimeException("본문을 추출할 수 없습니다.");
            }
            return buildScrapedData(url, domainStatus, doc, mainContent);
        } catch (RuntimeException alreadyClassified) {
            throw alreadyClassified;
        } catch (Exception playwrightError) {
            log.error("[Geo Scraping] Playwright 포함 스크래핑 최종 실패 - URL: {}, 원인: {}",
                    url, playwrightError.getMessage());
            throw new RuntimeException("웹페이지 데이터를 가져올 수 없습니다.");
        }
    }

    /**
     * 리다이렉트에 대한 제재가 없는 Jsoup에게 리다이렉트를 직접 따라가게 하여, 매 hop마다 URL 안전성을 다시 검사한다.
     */
    Document fetchStatically(String url) throws IOException {
        String current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            urlSafetyValidator.validate(current);
            Connection.Response response = Jsoup.connect(current)
                    .userAgent("Mozilla/5.0")
                    .timeout(5000)
                    .followRedirects(false)
                    .execute();
            int status = response.statusCode();
            String location = response.header("Location");
            if (status >= 300 && status < 400 && location != null && !location.isBlank()) {
                current = resolveRedirect(current, location);
                continue;
            }
            if (status >= 300) {
                throw new HttpStatusException("Unexpected redirect response", status, current);
            }
            return response.parse();
        }
        throw new IOException("리다이렉트가 너무 많습니다(최대 " + MAX_REDIRECTS + "회).");
    }

    /**
     * 상대경로가 들어오면 (예시: /login) base URL에 상대경로를 붙혀서 절대경로로 변환한다.
     */
    private String resolveRedirect(String base, String location) throws IOException {
        try {
            return URI.create(base).resolve(location.strip()).toString();
        } catch (IllegalArgumentException e) {
            throw new IOException("잘못된 리다이렉트 주소입니다: " + location);
        }
    }

    /**
     * 모든 요청(문서·스크립트·XHR 등)을 context.route로 가로채 URL 안전성을 검사한다. 브라우저가 따라간
     * 리다이렉트 요청은 route를 거치지 않으므로, 리다이렉트는 핸들러 안에서 hop마다 검사하며 직접 따라가고
     * 브라우저에는 3xx가 아닌 최종 응답만 돌려준다(guardRequest 참고).
     */
    Document renderByPlaywright(String url) {
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                    .setHeadless(true)
                    .setChromiumSandbox(CHROMIUM_SANDBOX));
            // Service Worker가 낸 요청은 page.route에 잡히지 않으므로 막는다.
            BrowserContext context = browser.newContext(new Browser.NewContextOptions()
                    .setServiceWorkers(ServiceWorkerPolicy.BLOCK));
            AtomicReference<String> blockedNavigation = new AtomicReference<>();
            // 입력 받은 모든 요청 URL의 안전성을 검사한다. 차단되면 route.abort()로 요청을 막는다.
            context.route("**/*", route -> guardRequest(route, blockedNavigation));

            Page page = context.newPage();
            page.onRequest(req -> log.info("[onRequest] {} redirectedFrom={}",
                    req.url(), req.redirectedFrom() == null ? null : req.redirectedFrom().url()));
            try {
                page.navigate(url,
                        new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(15000));
                page.waitForTimeout(1500);
            } catch (PlaywrightException e) {
                // 메인 문서(또는 그 리다이렉트)가 차단돼 이동이 실패한 경우만 차단 오류로 바꾼다.
                // 본문 로드 후 iframe / JS 이동이 차단된 것은 해당 요청만 막고 수집은 계속한다.
                throwIfBlocked(blockedNavigation);
                throw e;
            }
            // 본문 글만 가져오고 SKIPPED_RESOURCE_TYPES에 내포된 리소스는 받지 않기에 String html로 변환해 넘긴다.
            // 아래 코드 또한 사진/미디어 내부의 콘텐츠를 추출해야하는 로직으로 변경 시 SKIPPED_RESOURCE_TYPES를 제거하고,
            // page.content()를 바로 넘기면 된다.
            String html = page.content();
            browser.close();
            return Jsoup.parse(html, url);
        }
    }

    private void guardRequest(Route route, AtomicReference<String> blockedNavigation) {
        String requestUrl = route.request().url();
        try {
            urlSafetyValidator.validate(requestUrl);
        } catch (UnsafeUrlException e) {
            log.warn("[Geo Scraping] Playwright 요청 차단 - URL: {}, 원인: {}", requestUrl, e.getMessage());
            if (route.request().isNavigationRequest() && route.request().frame().parentFrame() == null) {
                blockedNavigation.compareAndSet(null, e.getMessage());
            }
            route.abort("blockedbyclient");
            return;
        }
        if (SKIPPED_RESOURCE_TYPES.contains(route.request().resourceType())) {
            route.abort();
            return;
        }
        boolean isMainDocument = route.request().isNavigationRequest()
                && route.request().frame().parentFrame() == null;
        String currentUrl = requestUrl;
        APIResponse response;
        try {
            response = route.fetch(new Route.FetchOptions().setMaxRedirects(0));
            // fulfill로 3xx를 돌려주면 브라우저가 따라가는 다음 요청은 route를 거치지 않는다(테스트로 확인됨).
            // 그래서 리다이렉트는 여기서 hop마다 검사하며 직접 따라가고, 브라우저에는 최종 응답만 준다.
            for (int hop = 0; isRedirect(response.status()); hop++) {
                String location = response.headers().get("location");
                if (location == null || location.isBlank() || hop >= MAX_REDIRECTS) {
                    response.dispose();
                    route.abort();
                    return;
                }
                String nextUrl = URI.create(currentUrl).resolve(location.strip()).toString();
                try {
                    urlSafetyValidator.validate(nextUrl);
                } catch (UnsafeUrlException e) {
                    log.warn("[Geo Scraping] Playwright 리다이렉트 차단 - {} -> {}, 원인: {}",
                            currentUrl, nextUrl, e.getMessage());
                    if (isMainDocument) {
                        blockedNavigation.compareAndSet(null, e.getMessage());
                    }
                    response.dispose();
                    route.abort("blockedbyclient");
                    return;
                }
                response.dispose();
                response = route.fetch(new Route.FetchOptions().setUrl(nextUrl).setMaxRedirects(0));
                currentUrl = nextUrl;
            }
        } catch (PlaywrightException | IllegalArgumentException e) {
            route.abort();
            return;
        }

        Route.FulfillOptions fulfill = new Route.FulfillOptions().setResponse(response);
        if (isMainDocument && !currentUrl.equals(requestUrl) && isHtml(response)) {
            // 브라우저는 자신이 아직 첫 URL에 있다고 알고 있으므로, 상대 경로가 최종 URL 기준으로 풀리도록 <base>를 넣는다.
            fulfill.setBody(injectBaseHref(response.text(), currentUrl));
        }
        route.fulfill(fulfill);
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean isHtml(APIResponse response) {
        String contentType = response.headers().get("content-type");
        return contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html");
    }

    static String injectBaseHref(String html, String baseUrl) {
        String baseTag = "<base href=\"" + baseUrl.replace("\"", "%22") + "\">";
        java.util.regex.Matcher head = HEAD_OPEN_TAG.matcher(html);
        if (head.find()) {
            return html.substring(0, head.end()) + baseTag + html.substring(head.end());
        }
        return baseTag + html;
    }

    private void throwIfBlocked(AtomicReference<String> blockedNavigation) {
        String reason = blockedNavigation.get();
        if (reason != null) {
            throw new UnsafeUrlException(reason);
        }
    }

    ScrapedData buildScrapedData(String url, DomainStatus domainStatus, Document doc, String mainContent) {
        ArrayNode jsonLd = extractJsonLd(doc);
        String documentType = classifyDocumentType(domainStatus, jsonLd, doc.text());
        String htmlText = buildHtmlText(doc, documentType, mainContent);
        return new ScrapedData(url, domainStatus.toString(), htmlText, jsonLd);
    }

    /**
     * 정적(Jsoup) 결과를 채택할지 판단한다. AI 서버의 하드 차단선([MAIN_CONTENT] 50자 미만)과
     * "Loading..." 같은 명백한 SPA shell placeholder만 기준으로 삼는다. 300자 기준은 AI 서버가
     * content_warning으로 붙이는 품질 경고일 뿐이라 여기서 재크롤 트리거로 쓰지 않는다.
     */
    boolean isSufficientBody(String mainContent) {
        if (mainContent == null) {
            return false;
        }
        String trimmed = mainContent.strip();
        if (trimmed.length() < HARD_BLOCK_MIN_CHARS) {
            return false;
        }
        return !SHELL_PLACEHOLDER.matcher(trimmed).matches();
    }

    /**
     * script[type=application/ld+json] 각각을 독립적으로 파싱합니다. 깨진 스크립트 하나 때문에
     * 정상 스크립트까지 버리지 않으며, 결과가 없으면 빈 ArrayNode를 반환합니다.
     */
    ArrayNode extractJsonLd(Document doc) {
        ArrayNode result = objectMapper.createArrayNode();
        for (Element script : doc.select("script[type=application/ld+json]")) {
            JsonNode parsed;
            try {
                parsed = objectMapper.readTree(script.data());
            } catch (Exception e) {
                log.warn("[Geo Scraping] JSON-LD 스크립트 파싱 실패, 건너뜀 - URL: {}, 원인: {}",
                        doc.location(), e.getMessage());
                continue;
            }
            if (parsed.isObject()) {
                result.add(parsed);
            } else if (parsed.isArray()) {
                parsed.forEach(element -> {
                    if (element.isObject()) {
                        result.add(element);
                    }
                });
            }
        }
        return result;
    }

    /**
     * json_ld의 @type을 우선 사용하고, 없으면 domain으로 폴백해 AI 서버의 document_type 분류 규칙을 따릅니다.
     */
    String classifyDocumentType(DomainStatus domain, JsonNode jsonLd, String visibleText) {
        Set<String> schemaTypes = new TreeSet<>();
        collectJsonLdTypes(jsonLd, schemaTypes);

        for (String schemaType : schemaTypes) {
            if (DOCUMENT_TYPE_BY_JSONLD.contains(schemaType)) {
                return switch (schemaType) {
                    case "newsarticle" -> "NEWS_ARTICLE";
                    case "article" -> "ARTICLE";
                    case "blogposting" -> "BLOG_ARTICLE";
                    case "course" -> "COURSE";
                    case "product" -> "PRODUCT";
                    default -> "WEB_PAGE";
                };
            }
        }

        String text = visibleText == null ? "" : visibleText.toLowerCase(Locale.KOREAN);
        return switch (domain) {
            case NEWS -> "NEWS_ARTICLE";
            case ECOMMERCE -> "PRODUCT";
            case EDUCATION -> classifyEducation(schemaTypes, text);
        };
    }

    private String classifyEducation(Set<String> schemaTypes, String visibleTextLower) {
        boolean isEduOrgByJsonLd = schemaTypes.stream().anyMatch(EDU_ORG_JSONLD_TYPES::contains);
        if (isEduOrgByJsonLd || EDU_ORG_KEYWORDS.matcher(visibleTextLower).find()) {
            return "EDUCATIONAL_ORGANIZATION";
        }
        if (COURSE_KEYWORDS.matcher(visibleTextLower).find()) {
            return "COURSE";
        }
        return "EDUCATION_ARTICLE";
    }

    private void collectJsonLdTypes(JsonNode node, Set<String> types) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            JsonNode typeNode = node.get("@type");
            if (typeNode != null) {
                if (typeNode.isArray()) {
                    typeNode.forEach(t -> {
                        if (t.isTextual()) {
                            types.add(t.asText().toLowerCase(Locale.ROOT));
                        }
                    });
                } else if (typeNode.isTextual()) {
                    types.add(typeNode.asText().toLowerCase(Locale.ROOT));
                }
            }
            node.fields().forEachRemaining(entry -> collectJsonLdTypes(entry.getValue(), types));
        } else if (node.isArray()) {
            node.forEach(child -> collectJsonLdTypes(child, types));
        }
    }

    /**
     * [DOCUMENT_TYPE] → [TITLE] → [AUTHOR] → [PUBLISHED] → [PUBLISHER] → [MAIN_CONTENT] 순서로
     * * 비어있지 않은 섹션만 "\n\n"으로 이어붙입니다. JSON-LD 값은 여기 주입하지 않습니다(렌더된 HTML만 사용).
     */
    String buildHtmlText(Document doc, String documentType, String mainContent) {
        StringBuilder builder = new StringBuilder();
        appendSection(builder, "DOCUMENT_TYPE", documentType);
        appendSection(builder, "TITLE", extractTitle(doc));
        appendSection(builder, "AUTHOR", extractMeta(doc, "meta[name=author]"));
        appendSection(builder, "PUBLISHED", firstNonBlank(
                extractMeta(doc, "meta[property=article:published_time]"),
                extractMeta(doc, "meta[name=date]")));
        appendSection(builder, "PUBLISHER", extractMeta(doc, "meta[property=og:site_name]"));
        appendSection(builder, "MAIN_CONTENT", mainContent);
        return builder.toString().strip();
    }

    private void appendSection(StringBuilder builder, String label, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (builder.length() > 0) {
            builder.append("\n\n");
        }
        builder.append('[').append(label).append(']').append("\n\n").append(value.strip());
    }

    private String extractTitle(Document doc) {
        return firstNonBlank(
                extractMeta(doc, "meta[property=og:title]"),
                extractMeta(doc, "meta[name=twitter:title]"),
                doc.title());
    }

    private String extractMeta(Document doc, String cssQuery) {
        Element meta = doc.selectFirst(cssQuery);
        return meta == null ? "" : meta.attr("content");
    }

    private String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return "";
    }

    String toMarkDown(Document doc) {
        Element root = doc.selectFirst("article");
        if (root == null)
            root = doc.selectFirst("main");
        if (root == null)
            root = doc.body();
        if (root == null)
            return "";

        Element clean = root.clone();
        clean.select("script, style, noscript, iframe, svg").remove();

        return htmlToMarkdown.convert(clean).strip();
    }
}
