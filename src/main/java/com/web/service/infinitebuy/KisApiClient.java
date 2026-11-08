package com.web.service.infinitebuy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.web.common.util.CommonUtil;
import com.web.common.util.RedisUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 한국투자증권 Open API (해외주식) 클라이언트
 * 접근토큰은 1일 유효 + 재발급 횟수 제한이 있어 메모리/Redis에 캐시한다.
 */
@Slf4j
@Component
public class KisApiClient {

	private static final String REAL_BASE = "https://openapi.koreainvestment.com:9443";
	private static final String MOCK_BASE = "https://openapivts.koreainvestment.com:29443";
	private static final String TOKEN_CACHE_KEY = "kis:accessToken";
	private static final DateTimeFormatter KIS_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

	@Value("${kis.app-key:}")                private String appKey;
	@Value("${kis.app-secret:}")             private String appSecret;
	@Value("${kis.account-no:}")             private String accountNo;   // 계좌번호 앞 8자리
	@Value("${kis.account-product-code:01}") private String accountProductCode;
	@Value("${kis.mock:false}")              private boolean mock;

	@Autowired private RedisUtil redisUtil;
	@Autowired private ObjectMapper objectMapper;

	private final RestTemplate restTemplate = new RestTemplate();

	private volatile String cachedToken;
	private volatile LocalDateTime tokenExpiresAt;

	public boolean isConfigured() {
		return !CommonUtil.isEmptyOrNull(appKey) && !CommonUtil.isEmptyOrNull(appSecret) && !CommonUtil.isEmptyOrNull(accountNo);
	}

	public boolean isMock() { return mock; }

	public String getMaskedAccount() {
		if (CommonUtil.isEmptyOrNull(accountNo) || accountNo.length() < 4) return "";
		return "****" + accountNo.substring(accountNo.length() - 4) + "-" + accountProductCode;
	}

	// ─────────────────────────────────────────────
	//  조회
	// ─────────────────────────────────────────────

	/** 현재가 / 전일종가 */
	public Map<String, Object> getQuote(String exchange, String symbol) throws Exception {
		Map<String, String> params = new LinkedHashMap<>();
		params.put("AUTH", "");
		params.put("EXCD", toQuoteExchange(exchange));
		params.put("SYMB", symbol);
		JsonNode out = get("/uapi/overseas-price/v1/quotations/price", "HHDFS00000300", params).path("output");

		Map<String, Object> quote = new HashMap<>();
		quote.put("last", decimal(out, "last"));
		quote.put("prevClose", decimal(out, "base"));
		quote.put("rate", decimal(out, "rate"));
		return quote;
	}

	/** 해당 종목 잔고. 보유하지 않으면 qty=0 */
	public Map<String, Object> getPosition(String exchange, String symbol) throws Exception {
		Map<String, String> params = account();
		params.put("OVRS_EXCG_CD", exchange);
		params.put("TR_CRCY_CD", "USD");
		params.put("CTX_AREA_FK200", "");
		params.put("CTX_AREA_NK200", "");
		JsonNode res = get("/uapi/overseas-stock/v1/trading/inquire-balance", trId("TTTS3012R"), params);

		Map<String, Object> pos = new HashMap<>();
		pos.put("qty", 0);
		pos.put("sellableQty", 0);
		pos.put("avgPrice", BigDecimal.ZERO);
		for (JsonNode item : res.path("output1")) {
			if (!symbol.equalsIgnoreCase(item.path("ovrs_pdno").asText())) continue;
			pos.put("qty", decimal(item, "ovrs_cblc_qty").intValue());
			pos.put("sellableQty", decimal(item, "ord_psbl_qty").intValue());
			pos.put("avgPrice", decimal(item, "pchs_avg_pric"));
			pos.put("lastPrice", decimal(item, "now_pric2"));
			pos.put("purchaseAmt", decimal(item, "frcr_pchs_amt1"));
			pos.put("evalAmt", decimal(item, "ovrs_stck_evlu_amt"));
			pos.put("pnl", decimal(item, "frcr_evlu_pfls_amt"));
			pos.put("pnlPct", decimal(item, "evlu_pfls_rt"));
		}
		return pos;
	}

	/** 주문 가능 외화(USD) 금액 */
	public BigDecimal getBuyingPower(String exchange, String symbol, BigDecimal price) throws Exception {
		Map<String, String> params = account();
		params.put("OVRS_EXCG_CD", exchange);
		params.put("OVRS_ORD_UNPR", price.toPlainString());
		params.put("ITEM_CD", symbol);
		JsonNode out = get("/uapi/overseas-stock/v1/trading/inquire-psamount", trId("TTTS3007R"), params).path("output");
		return decimal(out, "ord_psbl_frcr_amt");
	}

	/** 미체결 내역 */
	public List<Map<String, Object>> getUnfilledOrders(String exchange) throws Exception {
		Map<String, String> params = account();
		params.put("OVRS_EXCG_CD", exchange);
		params.put("SORT_SQN", "DS");
		params.put("CTX_AREA_FK200", "");
		params.put("CTX_AREA_NK200", "");
		JsonNode res = get("/uapi/overseas-stock/v1/trading/inquire-nccs", trId("TTTS3018R"), params);

		List<Map<String, Object>> list = new ArrayList<>();
		for (JsonNode o : res.path("output")) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("orderDate", o.path("ord_dt").asText());
			m.put("orderNo", o.path("odno").asText());
			m.put("symbol", o.path("pdno").asText());
			m.put("side", o.path("sll_buy_dvsn_cd_name").asText());
			m.put("qty", decimal(o, "ft_ord_qty"));
			m.put("price", decimal(o, "ft_ord_unpr3"));
			m.put("filledQty", decimal(o, "ft_ccld_qty"));
			m.put("unfilledQty", decimal(o, "nccs_qty"));
			list.add(m);
		}
		return list;
	}

	/** 주문 체결 내역 (yyyyMMdd ~ yyyyMMdd) */
	public List<Map<String, Object>> getExecutions(String exchange, String symbol, String from, String to) throws Exception {
		Map<String, String> params = account();
		params.put("PDNO", symbol);
		params.put("ORD_STRT_DT", from);
		params.put("ORD_END_DT", to);
		params.put("SLL_BUY_DVSN", "00");
		params.put("CCLD_NCCS_DVSN", "01"); // 체결분만
		params.put("OVRS_EXCG_CD", exchange);
		params.put("SORT_SQN", "DS");
		params.put("ORD_DT", "");
		params.put("ORD_GNO_BRNO", "");
		params.put("ODNO", "");
		params.put("CTX_AREA_NK200", "");
		params.put("CTX_AREA_FK200", "");
		JsonNode res = get("/uapi/overseas-stock/v1/trading/inquire-ccnl", trId("TTTS3035R"), params);

		List<Map<String, Object>> list = new ArrayList<>();
		for (JsonNode o : res.path("output")) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("orderDate", o.path("ord_dt").asText());
			m.put("orderTime", o.path("ord_tmd").asText());
			m.put("orderNo", o.path("odno").asText());
			m.put("side", o.path("sll_buy_dvsn_cd_name").asText());
			m.put("qty", decimal(o, "ft_ccld_qty"));
			m.put("price", decimal(o, "ft_ccld_unpr3"));
			m.put("amount", decimal(o, "ft_ccld_amt3"));
			m.put("status", o.path("prcs_stat_name").asText());
			list.add(m);
		}
		return list;
	}

	// ─────────────────────────────────────────────
	//  주문
	// ─────────────────────────────────────────────

	/**
	 * 미국 주식 주문
	 * @param type LOC / LIMIT / MOC  (LOC·MOC는 실전 계좌에서만 지원)
	 * @return 주문번호
	 */
	public String placeOrder(String exchange, String symbol, String side, String type, int qty, BigDecimal price) throws Exception {
		boolean buy = InfiniteBuyStrategy.SIDE_BUY.equals(side);
		String ordDvsn;
		switch (type) {
			case InfiniteBuyStrategy.TYPE_LOC:   ordDvsn = "34"; break;
			case InfiniteBuyStrategy.TYPE_MOC:   ordDvsn = "33"; break;
			case InfiniteBuyStrategy.TYPE_LIMIT: ordDvsn = "00"; break;
			default: throw new IllegalArgumentException("지원하지 않는 주문 유형: " + type);
		}
		if (buy && InfiniteBuyStrategy.TYPE_MOC.equals(type)) {
			throw new IllegalArgumentException("MOC는 매도만 가능합니다.");
		}

		Map<String, String> body = account();
		body.put("OVRS_EXCG_CD", exchange);
		body.put("PDNO", symbol);
		body.put("ORD_QTY", String.valueOf(qty));
		body.put("OVRS_ORD_UNPR", price == null ? "0" : price.toPlainString());
		body.put("CTAC_TLNO", "");
		body.put("MGCO_APTM_ODNO", "");
		body.put("SLL_TYPE", buy ? "" : "00");
		body.put("ORD_SVR_DVSN_CD", "0");
		body.put("ORD_DVSN", ordDvsn);

		String trId = mock ? (buy ? "VTTT1002U" : "VTTT1001U") : (buy ? "TTTT1002U" : "TTTT1006U");
		JsonNode res = exchange(HttpMethod.POST, baseUrl() + "/uapi/overseas-stock/v1/trading/order", trId, body);
		return res.path("output").path("ODNO").asText();
	}

	// ─────────────────────────────────────────────
	//  내부
	// ─────────────────────────────────────────────

	private String baseUrl() { return mock ? MOCK_BASE : REAL_BASE; }

	private String trId(String realTrId) {
		return mock ? "V" + realTrId.substring(1) : realTrId;
	}

	private Map<String, String> account() {
		Map<String, String> m = new LinkedHashMap<>();
		m.put("CANO", accountNo);
		m.put("ACNT_PRDT_CD", accountProductCode);
		return m;
	}

	private JsonNode get(String path, String trId, Map<String, String> params) throws Exception {
		UriComponentsBuilder b = UriComponentsBuilder.fromHttpUrl(baseUrl() + path);
		for (Map.Entry<String, String> e : params.entrySet()) b.queryParam(e.getKey(), e.getValue());
		return exchange(HttpMethod.GET, b.build().toUriString(), trId, null);
	}

	private JsonNode exchange(HttpMethod method, String url, String trId, Object body) throws Exception {
		if (!isConfigured()) throw new IllegalStateException("한국투자증권 API 키가 설정되지 않았습니다. (kis.app-key / app-secret / account-no)");

		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_JSON);
		headers.set("authorization", "Bearer " + getAccessToken());
		headers.set("appkey", appKey);
		headers.set("appsecret", appSecret);
		headers.set("tr_id", trId);
		headers.set("custtype", "P");

		String raw;
		try {
			ResponseEntity<String> res = restTemplate.exchange(url, method, new HttpEntity<>(body, headers), String.class);
			raw = res.getBody();
		} catch (HttpStatusCodeException e) {
			raw = e.getResponseBodyAsString();
			if (CommonUtil.isEmptyOrNull(raw)) throw new IllegalStateException("KIS HTTP " + e.getRawStatusCode());
		}

		JsonNode json = objectMapper.readTree(raw);
		if (!"0".equals(json.path("rt_cd").asText())) {
			String msg = json.path("msg1").asText(json.path("error_description").asText("알 수 없는 오류"));
			// 토큰 만료 시 캐시를 비워 다음 호출에서 재발급
			if ("EGW00123".equals(json.path("msg_cd").asText())) clearToken();
			throw new IllegalStateException("KIS 오류 [" + json.path("msg_cd").asText() + "] " + msg.trim());
		}
		return json;
	}

	private synchronized String getAccessToken() throws Exception {
		LocalDateTime now = LocalDateTime.now();
		if (cachedToken != null && tokenExpiresAt != null && now.isBefore(tokenExpiresAt.minusMinutes(10))) {
			return cachedToken;
		}

		// 서버 재시작 시 Redis 캐시 재사용 (토큰 발급은 1분당 1회 제한)
		try {
			String cached = redisUtil.getValues(TOKEN_CACHE_KEY);
			if (!CommonUtil.isEmptyOrNull(cached)) {
				JsonNode c = objectMapper.readTree(cached);
				LocalDateTime exp = LocalDateTime.parse(c.path("expiresAt").asText(), KIS_DT);
				if (now.isBefore(exp.minusMinutes(10)) && appKey.equals(c.path("appKey").asText())) {
					cachedToken = c.path("token").asText();
					tokenExpiresAt = exp;
					return cachedToken;
				}
			}
		} catch (Exception e) {
			log.warn("[KIS] Redis 토큰 캐시 조회 실패: {}", e.getMessage());
		}

		Map<String, String> body = new HashMap<>();
		body.put("grant_type", "client_credentials");
		body.put("appkey", appKey);
		body.put("appsecret", appSecret);
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_JSON);

		String raw;
		try {
			raw = restTemplate.postForObject(baseUrl() + "/oauth2/tokenP", new HttpEntity<>(body, headers), String.class);
		} catch (HttpStatusCodeException e) {
			throw new IllegalStateException("KIS 토큰 발급 실패: " + e.getResponseBodyAsString());
		}
		JsonNode json = objectMapper.readTree(raw);
		String token = json.path("access_token").asText();
		if (CommonUtil.isEmptyOrNull(token)) throw new IllegalStateException("KIS 토큰 발급 실패: " + raw);

		String expStr = json.path("access_token_token_expired").asText();
		LocalDateTime exp = CommonUtil.isEmptyOrNull(expStr)
				? now.plusSeconds(json.path("expires_in").asLong(86400))
				: LocalDateTime.parse(expStr, KIS_DT);

		cachedToken = token;
		tokenExpiresAt = exp;
		try {
			Map<String, String> c = new HashMap<>();
			c.put("token", token);
			c.put("expiresAt", exp.format(KIS_DT));
			c.put("appKey", appKey);
			redisUtil.setValues(TOKEN_CACHE_KEY, objectMapper.writeValueAsString(c));
		} catch (Exception e) {
			log.warn("[KIS] Redis 토큰 캐시 저장 실패: {}", e.getMessage());
		}
		log.info("[KIS] 접근토큰 발급 (만료 {})", exp);
		return token;
	}

	private synchronized void clearToken() {
		cachedToken = null;
		tokenExpiresAt = null;
		try { redisUtil.deleteValues(TOKEN_CACHE_KEY); } catch (Exception ignored) {}
	}

	/** 주문 거래소 코드 → 시세 거래소 코드 */
	private static String toQuoteExchange(String exchange) {
		switch (exchange) {
			case "NYSE": return "NYS";
			case "AMEX": return "AMS";
			default:     return "NAS";
		}
	}

	private static BigDecimal decimal(JsonNode node, String field) {
		String v = node.path(field).asText("").trim();
		if (v.isEmpty()) return BigDecimal.ZERO;
		try { return new BigDecimal(v); } catch (NumberFormatException e) { return BigDecimal.ZERO; }
	}
}
