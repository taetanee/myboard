package com.web.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.web.common.util.CommonUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/**
 * 시장 페이지 '시가총액 순위' 탭(/market/marketcap)용 데이터: 시가총액 1~100위 + PER 등 지표. market 으로 범위를 고른다.
 * - world: 전 세계 (순위는 companiesmarketcap)
 * - nyse / nasdaq: 뉴욕증권거래소 · 나스닥 상장 종목 (순위는 Yahoo 거래소별 screener, 우선주 · 같은 회사 두 번째 종목은 뺀다)
 * - kospi: 코스피 상장 보통주 (순위 · 한글 이름 · 주가 · PER · 선행 PER · PBR · 배당은 네이버 증권, 1년 등락만 Yahoo)
 *   Yahoo 에는 한국 종목 PER · PBR 이 비어 있어 네이버를 쓴다. 시가총액은 다른 탭과 같이 달러로 바꿔 보낸다
 * - 순위 · 시가총액(달러) · 국가 · PER(달러로 맞춘 값): companiesmarketcap.com CSV 내려받기
 * - 주가 · 전일 대비 · 1년 등락 · PER · 선행 PER · PBR · 배당수익률: Yahoo Finance quote (쿠키 + crumb 필요)
 * Yahoo 는 해외 상장(ADR) · 한국 종목 지표가 틀리거나 비는 일이 있어 아래처럼 거른다.
 * - PER: Yahoo 값, 없으면 companiesmarketcap 값 (음수면 적자)
 * - PBR: 거래 통화와 재무제표 통화가 같을 때만 (다르면 Yahoo 가 단위를 섞어 수십~수천 배로 나온다)
 * - 배당수익률: Yahoo 에 지난 1년 배당 기록이 있을 때만
 * Yahoo 가 막혀도 순위는 보여주도록 지표만 비운다. 결과는 Redis 에 30분 캐시한다.
 */
@Service
@Slf4j
public class MarketCapService {

	// 응답 형식을 바꾸면 버전을 올린다
	private static final String CACHE_KEY = "cache:market_cap:v6:";      // + market
	private static final String BACKUP_KEY = "cache:market_cap_last:v3:"; // + market, 순위 사이트가 막혔을 때 쓸 마지막 값
	// 화면 탭 → Yahoo 거래소 코드 (NYQ: 뉴욕증권거래소, NMS: 나스닥 글로벌 셀렉트 · 큰 회사는 모두 여기)
	private static final Map<String, String> EXCHANGES = new HashMap<>();
	static {
		EXCHANGES.put("nyse", "NYQ");
		EXCHANGES.put("nasdaq", "NMS");
	}
	// companiesmarketcap 에 티커가 다르게 올라 있어 국가를 못 찾는 종목
	private static final Map<String, String> COUNTRY_FIX = new HashMap<>();
	static {
		COUNTRY_FIX.put("SKHY", "South Korea");
		COUNTRY_FIX.put("FER", "Spain");
	}
	private static final long CACHE_SECONDS = 30 * 60;
	private static final long BACKUP_SECONDS = 7 * 24 * 60 * 60;
	private static final int TOP = 100;

	private static final String RANK_URL = "https://companiesmarketcap.com/?download=csv";
	private static final String PE_URL = "https://companiesmarketcap.com/top-companies-by-pe-ratio/?download=csv";
	private static final String SCREENER_URL = "https://query2.finance.yahoo.com/v1/finance/screener?crumb=%s&lang=en-US&region=US";
	private static final String NAVER_RANK_URL = "https://m.stock.naver.com/api/stocks/marketValue/KOSPI?page=%d&pageSize=100";
	private static final String NAVER_STOCK_URL = "https://m.stock.naver.com/api/stock/%s/integration";
	private static final String QUOTE_URL = "https://query2.finance.yahoo.com/v7/finance/quote?symbols=%s&crumb=%s";
	private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Safari/537.36";

	private final ObjectMapper mapper = new ObjectMapper();

	// Yahoo 쿠키 · crumb (한 번 받으면 계속 쓰고, 거절당하면 다시 받는다)
	private volatile String yahooCookie;
	private volatile String yahooCrumb;

	@Autowired
	private CommonUtil commonUtil;

	@Autowired
	private com.web.common.util.ScrapeGuard scrapeGuard;

	@SuppressWarnings("unchecked")
	public Map<String, Object> getMarketCap(String market) throws Exception {
		if (!"world".equals(market) && !"kospi".equals(market) && !"snp500".equals(market) && !EXCHANGES.containsKey(market)) market = "world";
		String cached = commonUtil.getCache(CACHE_KEY + market);
		if (cached != null) {
			return mapper.readValue(cached, Map.class);
		}
		// 캐시가 비었을 때 같은 탭 요청이 몰려도 한 요청만 새로 받는다 (S&P 500 한 번에 외부 요청 70번 남짓)
		synchronized (commonUtil.lockFor(CACHE_KEY + market)) {
			cached = commonUtil.getCache(CACHE_KEY + market);
			if (cached != null) return mapper.readValue(cached, Map.class);
			// 최근에 실패했으면 쉬는 동안 외부 사이트를 다시 부르지 않고 마지막 값을 준다
			if (commonUtil.getCache(FAIL_KEY + market) != null) {
				String backup = commonUtil.getCache(BACKUP_KEY + market);
				if (backup != null) return mapper.readValue(backup, Map.class);
				throw new Exception("데이터를 불러오지 못했어요. 잠시 후 다시 시도해 주세요.");
			}
			Map<String, Object> result;
			try {
				result = "world".equals(market) ? build() : "kospi".equals(market) ? buildKospi()
						: "snp500".equals(market) ? buildSnp500() : buildExchange(EXCHANGES.get(market));
				result.put("market", market);
				attachSparks((List<Map<String, Object>>) result.get("companies"));
			} catch (Exception e) {
				log.warn("시가총액 순위를 못 받음 ({}, {}초 쉼): {}", market, FAIL_COOLDOWN_SECONDS, e.getMessage());
				commonUtil.setCache(FAIL_KEY + market, "1", FAIL_COOLDOWN_SECONDS);
				String backup = commonUtil.getCache(BACKUP_KEY + market);
				if (backup == null) throw e;
				return mapper.readValue(backup, Map.class);
			}
			String json = mapper.writeValueAsString(result);
			commonUtil.setCache(CACHE_KEY + market, json, CACHE_SECONDS);
			commonUtil.setCache(BACKUP_KEY + market, json, BACKUP_SECONDS);
			return result;
		}
	}

	private static final String NAVER_METRICS_KEY = "cache:naver_metrics:v1"; // 코스피 종목별 PER · PBR · 배당
	private static final long NAVER_METRICS_SECONDS = 6 * 60 * 60;
	private static final String FAIL_KEY = "cache:market_cap:fail:"; // + market
	private static final long FAIL_COOLDOWN_SECONDS = 5 * 60;

	/**
	 * 여러 탭이 같이 쓰는 큰 파일(companiesmarketcap CSV 각 0.8MB, S&P 500 목록)은 글자 그대로 따로 캐시한다:
	 * 전 세계 · S&P 500 · 뉴욕 · 나스닥 탭이 30분마다 각자 내려받지 않게
	 */
	private String cachedText(String url, String key, long seconds) throws Exception {
		String hit = commonUtil.getCache(key);
		if (hit != null) return hit;
		synchronized (commonUtil.lockFor(key)) {
			hit = commonUtil.getCache(key);
			if (hit != null) return hit;
			String text = getText(url, Collections.emptyMap(), 15000);
			commonUtil.setCache(key, text, seconds);
			return text;
		}
	}

	private Map<String, Object> build() throws Exception {
		List<Map<String, Object>> rows = fetchRanking();
		Map<String, Double> cmcPe = new HashMap<>();
		try {
			cmcPe = fetchPe();
		} catch (Exception e) {
			log.warn("PER CSV 를 못 받음: {}", e.getMessage());
		}

		Map<String, JsonNode> quotes = new HashMap<>();
		try {
			List<String> symbols = new ArrayList<>();
			for (Map<String, Object> r : rows) symbols.add((String) r.get("symbol"));
			symbols.add("KRW=X"); // 원 · 달러 환율 (화면의 '원' 단위)
			quotes = fetchQuotes(symbols);
		} catch (Exception e) {
			log.warn("Yahoo 지표를 못 받음 (순위만 보여줌): {}", e.getMessage());
		}

		for (Map<String, Object> r : rows) putMetrics(r, quotes.get((String) r.get("symbol")), cmcPe);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("updatedAt", Instant.now().toString());
		result.put("usdKrw", num(quotes.get("KRW=X"), "regularMarketPrice")); // 1달러 = 몇 원 (못 받으면 null)
		result.put("companies", rows);
		return result;
	}

	// ───────────────────────── S&P 500 구성 종목 ─────────────────────────

	// 구성 종목 목록: GitHub datasets/s-and-p-500-companies (위키백과 목록을 주기적으로 옮겨 둔 CSV). 종목이 바뀌면 거기서 따라 바뀐다
	private static final String SNP500_URL = "https://raw.githubusercontent.com/datasets/s-and-p-500-companies/main/data/constituents.csv";
	private static final int QUOTE_BATCH = 100;

	/**
	 * S&P 500 구성 종목 전부(약 500개)를 시가총액 순으로. 시가총액 · 지표는 Yahoo quote.
	 * 한 회사 종목이 둘이면(GOOGL · GOOG, FOXA · FOX, NWSA · NWS) 하나만: 전 세계 탭과 같은 티커가 있으면 그쪽
	 */
	private Map<String, Object> buildSnp500() throws Exception {
		// Symbol,Security,GICS Sector,GICS Sub-Industry,Headquarters Location,Date added,CIK,Founded
		String[] lines = cachedText(SNP500_URL, "cache:snp500_members:v1", 24 * 60 * 60).split("\r?\n");
		List<String[]> members = new ArrayList<>(); // { Yahoo 티커, 이름, CIK }
		for (int i = 1; i < lines.length; i++) {
			List<String> f = parseCsvLine(lines[i]);
			if (f.size() < 7 || f.get(0).isEmpty()) continue;
			members.add(new String[]{ f.get(0).replace('.', '-'), f.get(1), f.get(6) }); // BRK.B → BRK-B (Yahoo 표기)
		}
		if (members.size() < 400) throw new Exception("S&P 500 목록 형식이 바뀜 (" + members.size() + "개)");

		Map<String, String> country = new HashMap<>();
		Map<String, Double> cmcPe = new HashMap<>();
		try {
			for (Map<String, Object> r : parseRanking(Integer.MAX_VALUE)) country.put((String) r.get("symbol"), (String) r.get("country"));
			cmcPe = fetchPe();
		} catch (Exception e) {
			log.warn("국가 · PER CSV 를 못 받음: {}", e.getMessage());
		}

		Map<String, JsonNode> quotes = new HashMap<>();
		List<String> symbols = new ArrayList<>();
		for (String[] m : members) symbols.add(m[0]);
		for (int i = 0; i < symbols.size(); i += QUOTE_BATCH) {
			try {
				quotes.putAll(fetchQuotes(symbols.subList(i, Math.min(i + QUOTE_BATCH, symbols.size()))));
			} catch (Exception e) {
				log.warn("S&P 500 지표 일부를 못 받음 ({}~): {}", symbols.get(i), e.getMessage());
			}
		}
		Double usdKrw = null;
		try {
			usdKrw = num(fetchQuotes(Collections.singletonList("KRW=X")).get("KRW=X"), "regularMarketPrice");
		} catch (Exception e) {
			log.warn("환율을 못 받음: {}", e.getMessage());
		}

		// 회사(CIK)마다 하나
		Map<String, Map<String, Object>> byCik = new LinkedHashMap<>();
		for (String[] m : members) {
			JsonNode q = quotes.get(m[0]);
			Double cap = num(q, "marketCap");
			if (cap == null) continue;
			Map<String, Object> prev = byCik.get(m[2]);
			if (prev != null && (country.containsKey(prev.get("symbol")) || !country.containsKey(m[0]))) continue;
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("name", m[1].replaceAll("\\s*\\(Class [A-Z]\\)$", ""));
			r.put("symbol", m[0]);
			r.put("marketCap", cap); // 달러
			r.put("country", country.getOrDefault(m[0], "United States"));
			putMetrics(r, q, cmcPe);
			byCik.put(m[2], r);
		}
		List<Map<String, Object>> rows = new ArrayList<>(byCik.values());
		if (rows.size() < 400) throw new Exception("S&P 500 시가총액을 못 받음 (" + rows.size() + "개)");
		rows.sort((a, b) -> Double.compare((Double) b.get("marketCap"), (Double) a.get("marketCap")));
		for (int i = 0; i < rows.size(); i++) {
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("rank", i + 1); // 순위를 맨 앞 칸에
			r.putAll(rows.get(i));
			rows.set(i, r);
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("updatedAt", Instant.now().toString());
		result.put("usdKrw", usdKrw);
		result.put("companies", rows);
		return result;
	}

	// 뉴욕증권거래소 · 나스닥: Yahoo screener 가 시가총액 순으로 주는 종목에 지표가 함께 들어 있다
	private Map<String, Object> buildExchange(String exchange) throws Exception {
		Map<String, String> country = new HashMap<>();
		Map<String, Double> cmcPe = new HashMap<>();
		try {
			for (Map<String, Object> r : parseRanking(Integer.MAX_VALUE)) country.put((String) r.get("symbol"), (String) r.get("country"));
			cmcPe = fetchPe();
		} catch (Exception e) {
			log.warn("국가 · PER CSV 를 못 받음: {}", e.getMessage());
		}

		List<Map<String, Object>> rows = new ArrayList<>();
		Map<String, Map<String, Object>> byName = new HashMap<>();
		for (JsonNode q : screener(exchange)) {
			String symbol = q.path("symbol").asText("");
			String name = q.path("longName").asText(q.path("shortName").asText(symbol));
			Double cap = num(q, "marketCap");
			// 우선주(JPM-PC 처럼 -P 로 끝남)는 뺀다: 시가총액이 회사 전체라 본주와 순위가 겹친다
			if (symbol.isEmpty() || cap == null || symbol.matches(".*-P[A-Z]?$")) continue;
			// 한 회사 종목이 둘이면(GOOG · GOOGL, BRK-A · BRK-B) 하나만: 전 세계 탭과 같은 티커(companiesmarketcap 에 있는 쪽)를 쓴다
			Map<String, Object> r = byName.get(name);
			if (r != null) {
				if (country.containsKey(r.get("symbol")) || !country.containsKey(symbol)) continue;
			} else {
				if (rows.size() == TOP) break;
				r = new LinkedHashMap<>();
				r.put("rank", rows.size() + 1);
				r.put("name", name);
				byName.put(name, r);
				rows.add(r);
			}
			r.put("symbol", symbol);
			r.put("marketCap", cap); // 달러
			r.put("country", country.getOrDefault(symbol, COUNTRY_FIX.get(symbol)));
			putMetrics(r, q, cmcPe);
		}
		if (rows.size() < 10) throw new Exception("거래소 순위를 못 받음 " + exchange);

		Double usdKrw = null;
		try {
			usdKrw = num(fetchQuotes(Collections.singletonList("KRW=X")).get("KRW=X"), "regularMarketPrice");
		} catch (Exception e) {
			log.warn("환율을 못 받음: {}", e.getMessage());
		}
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("updatedAt", Instant.now().toString());
		result.put("usdKrw", usdKrw);
		result.put("companies", rows);
		return result;
	}

	// ───────────────────────── 코스피 (네이버 증권) ─────────────────────────

	private Map<String, Object> buildKospi() throws Exception {
		Double usdKrw = num(fetchQuotes(Collections.singletonList("KRW=X")).get("KRW=X"), "regularMarketPrice");
		if (usdKrw == null) throw new Exception("환율을 못 받음");

		// 시가총액 순위: ETF · 우선주(종목코드가 0 으로 안 끝남)를 빼고 보통주만 100개
		List<Map<String, Object>> rows = new ArrayList<>();
		for (int page = 1; page <= 3 && rows.size() < TOP; page++) {
			JsonNode stocks = mapper.readTree(getText(String.format(NAVER_RANK_URL, page), Collections.emptyMap(), 10000)).path("stocks");
			if (stocks.size() == 0) break;
			for (JsonNode st : stocks) {
				String code = st.path("itemCode").asText("");
				Double capEok = naverNum(st.path("marketValue").asText()); // 억 원
				if (!"stock".equals(st.path("stockEndType").asText()) || !code.endsWith("0") || capEok == null) continue;
				Map<String, Object> r = new LinkedHashMap<>();
				r.put("rank", rows.size() + 1);
				r.put("name", st.path("stockName").asText(code));
				r.put("symbol", code + ".KS");
				r.put("marketCap", capEok * 1e8 / usdKrw); // 달러
				r.put("country", "South Korea");
				r.put("price", naverNum(st.path("closePrice").asText()));
				r.put("currency", "KRW");
				r.put("changePct", naverNum(st.path("fluctuationsRatio").asText()));
				rows.add(r);
				if (rows.size() == TOP) break;
			}
		}
		if (rows.size() < 10) throw new Exception("코스피 순위를 못 받음");

		// 종목별 PER · 선행 PER · PBR · 배당: 종목마다 한 번씩 불러야 한다.
		// 하루에 한 번 정도만 바뀌는 값이라 종목별로 6시간 캐시하고, 캐시에 없는 종목만 4개씩 동시에 부른다
		// (30분마다 네이버에 100번씩 몰아 부르지 않게)
		Map<String, Map<String, Object>> naverMemo = new java.util.concurrent.ConcurrentHashMap<>();
		try {
			String memo = commonUtil.getCache(NAVER_METRICS_KEY);
			if (memo != null) naverMemo.putAll(mapper.readValue(memo, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Map<String, Object>>>() {}));
		} catch (Exception e) {
			log.debug("네이버 지표 캐시를 못 읽음: {}", e.getMessage());
		}
		int fetchedNow = 0;
		java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
		try {
			List<java.util.concurrent.Future<?>> jobs = new ArrayList<>();
			for (Map<String, Object> r : rows) {
				String code = ((String) r.get("symbol")).replace(".KS", "");
				Map<String, Object> hit = naverMemo.get(code);
				// 종목마다 받은 시각(_at)을 보고 6시간이 지났으면 다시 받는다
				if (hit != null && hit.get("_at") instanceof Number
						&& System.currentTimeMillis() - ((Number) hit.get("_at")).longValue() < NAVER_METRICS_SECONDS * 1000) {
					for (Map.Entry<String, Object> e : hit.entrySet()) if (!"_at".equals(e.getKey())) r.put(e.getKey(), e.getValue());
					continue;
				}
				fetchedNow++;
				jobs.add(pool.submit(() -> {
					try {
						JsonNode infos = mapper.readTree(getText(String.format(NAVER_STOCK_URL, code), Collections.emptyMap(), 8000)).path("totalInfos");
						Map<String, Object> m = new LinkedHashMap<>();
						for (JsonNode info : infos) {
							String key = info.path("code").asText();
							Double v = naverNum(info.path("value").asText());
							if ("per".equals(key)) m.put("per", v);
							else if ("cnsPer".equals(key)) m.put("forwardPer", v);
							else if ("pbr".equals(key)) m.put("pbr", v);
							else if ("dividendYieldRatio".equals(key)) m.put("dividendYield", v); // % 단위
						}
						r.putAll(m);
						if (!m.isEmpty()) {
							Map<String, Object> saved = new LinkedHashMap<>(m);
							saved.put("_at", System.currentTimeMillis());
							naverMemo.put(code, saved);
						}
					} catch (Exception e) {
						log.debug("네이버 지표를 못 받음 {}: {}", code, e.getMessage());
					}
				}));
			}
			for (java.util.concurrent.Future<?> j : jobs) {
				try {
					j.get(20, java.util.concurrent.TimeUnit.SECONDS);
				} catch (Exception e) {
					j.cancel(true); // 늦으면 그 종목 지표만 비운다
				}
			}
		} finally {
			pool.shutdownNow();
		}
		// 새로 받은 게 있으면 캐시를 고친다 (종목별 _at 으로 6시간을 따로 센다. 통째 키는 하루 두고 지운다)
		if (fetchedNow > 0) {
			try {
				commonUtil.setCache(NAVER_METRICS_KEY, mapper.writeValueAsString(naverMemo), 24 * 60 * 60);
			} catch (Exception e) {
				log.debug("네이버 지표 캐시를 못 씀: {}", e.getMessage());
			}
		}

		// 1년 등락: Yahoo (못 받으면 비움)
		try {
			List<String> symbols = new ArrayList<>();
			for (Map<String, Object> r : rows) symbols.add((String) r.get("symbol"));
			Map<String, JsonNode> quotes = fetchQuotes(symbols);
			for (Map<String, Object> r : rows) r.put("yearChangePct", num(quotes.get((String) r.get("symbol")), "fiftyTwoWeekChangePercent"));
		} catch (Exception e) {
			log.warn("코스피 1년 등락을 못 받음: {}", e.getMessage());
		}
		for (Map<String, Object> r : rows) {
			for (String k : new String[]{"per", "forwardPer", "pbr", "dividendYield", "yearChangePct"}) r.putIfAbsent(k, null);
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("updatedAt", Instant.now().toString());
		result.put("usdKrw", usdKrw);
		result.put("companies", rows);
		return result;
	}

	// 네이버 숫자 글자 → 숫자: '9,757,439' · '5.25배' · '1.00%' · '-11.88'. 'N/A' 같은 건 null
	private static Double naverNum(String s) {
		if (s == null) return null;
		String t = s.replaceAll("[^0-9.\\-]", "");
		if (t.isEmpty() || t.equals("-") || t.equals(".")) return null;
		try {
			return Double.parseDouble(t);
		} catch (Exception e) {
			return null;
		}
	}

	// Yahoo quote(또는 screener 결과) 한 종목 → 화면 지표
	private static void putMetrics(Map<String, Object> r, JsonNode q, Map<String, Double> cmcPe) {
		{
			r.put("price", num(q, "regularMarketPrice"));
			r.put("currency", q == null ? null : q.path("currency").asText(null));
			r.put("changePct", num(q, "regularMarketChangePercent"));
			boolean sameCurrency = q != null && q.path("currency").asText("").equals(q.path("financialCurrency").asText("-"));
			Double per = num(q, "trailingPE");
			if (per == null) per = cmcPe.get((String) r.get("symbol")); // 음수 = 적자
			r.put("per", per);
			r.put("forwardPer", num(q, "forwardPE"));
			Double pbr = sameCurrency ? num(q, "priceToBook") : null;
			r.put("pbr", pbr != null && pbr > 0 && pbr < 0.05 ? null : pbr); // BRK-B 처럼 0.001 로 나오는 오류는 뺀다
			r.put("dividendYield", num(q, "trailingAnnualDividendYield") != null ? num(q, "dividendYield") : null); // % 단위 (0.31 = 0.31%)
			r.put("yearChangePct", num(q, "fiftyTwoWeekChangePercent")); // 최근 1년 주가 등락률(%)
		}
	}

	private static Double num(JsonNode q, String key) {
		if (q == null || !q.path(key).isNumber()) return null;
		double v = q.path(key).asDouble();
		return Double.isFinite(v) ? v : null;
	}

	// ───────────────────────── 순위 (companiesmarketcap CSV) ─────────────────────────

	private List<Map<String, Object>> fetchRanking() throws Exception {
		return parseRanking(TOP);
	}

	// CSV 에는 1만 곳 넘게 들어 있다. limit 만큼만 읽는다
	private List<Map<String, Object>> parseRanking(int limit) throws Exception {
		String csv = cachedText(RANK_URL, "cache:cmc_rank_csv:v1", CACHE_SECONDS);
		List<Map<String, Object>> rows = new ArrayList<>();
		String[] lines = csv.split("\r?\n");
		// "Rank","Name","Symbol","marketcap","price (USD)","country"
		for (int i = 1; i < lines.length && rows.size() < limit; i++) {
			List<String> f = parseCsvLine(lines[i]);
			if (f.size() < 6 || f.get(2).isEmpty()) continue;
			Map<String, Object> r = new LinkedHashMap<>();
			r.put("rank", rows.size() + 1);
			r.put("name", f.get(1));
			r.put("symbol", f.get(2));
			r.put("marketCap", parseDouble(f.get(3)));  // 달러
			r.put("priceUsd", parseDouble(f.get(4)));
			r.put("country", f.get(5));
			rows.add(r);
		}
		if (rows.size() < 10) throw new Exception("순위 CSV 형식이 바뀜");
		return rows;
	}

	// "Rank","Name","Symbol","pe_ratio_ttm","price (USD)","country" → 종목별 PER
	private Map<String, Double> fetchPe() throws Exception {
		String csv = cachedText(PE_URL, "cache:cmc_pe_csv:v1", CACHE_SECONDS);
		Map<String, Double> pe = new HashMap<>();
		String[] lines = csv.split("\r?\n");
		for (int i = 1; i < lines.length; i++) {
			List<String> f = parseCsvLine(lines[i]);
			if (f.size() < 4) continue;
			Double v = parseDouble(f.get(3));
			if (v != null && v != 0) pe.put(f.get(2), v);
		}
		return pe;
	}

	private static Double parseDouble(String s) {
		try {
			return Double.parseDouble(s);
		} catch (Exception e) {
			return null;
		}
	}

	// 따옴표로 감싼 칸 안의 쉼표 · 두 번 쓴 따옴표("") 를 처리한다
	private static List<String> parseCsvLine(String line) {
		List<String> out = new ArrayList<>();
		StringBuilder cur = new StringBuilder();
		boolean quoted = false;
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (quoted) {
				if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
				else if (c == '"') quoted = false;
				else cur.append(c);
			} else if (c == '"') {
				quoted = true;
			} else if (c == ',') {
				out.add(cur.toString());
				cur.setLength(0);
			} else {
				cur.append(c);
			}
		}
		out.add(cur.toString());
		return out;
	}

	// ───────────────────────── 지표 (Yahoo quote) ─────────────────────────

	// crumb 가 만료되면 Yahoo 는 401 (가끔 403) 을 준다. 그때만 crumb 를 다시 받는다
	private static boolean isAuthError(Exception e) {
		String m = String.valueOf(e.getMessage());
		return m.contains("HTTP 401") || m.contains("HTTP 403");
	}

	private Map<String, JsonNode> fetchQuotes(List<String> symbols) throws Exception {
		if (yahooCrumb == null) refreshCrumb();
		JsonNode json;
		try {
			json = quote(symbols);
		} catch (Exception e) {
			if (!isAuthError(e)) throw e; // 429(너무 자주) · 5xx 에 crumb 를 다시 받으며 또 부르면 더 막힌다
			refreshCrumb(); // crumb 가 만료됐을 수 있어 한 번만 다시 받는다
			json = quote(symbols);
		}
		Map<String, JsonNode> bySymbol = new HashMap<>();
		for (JsonNode q : json.path("quoteResponse").path("result")) {
			bySymbol.put(q.path("symbol").asText(), q);
		}
		return bySymbol;
	}

	// 거래소 종목을 시가총액 큰 순서로 (우선주 · 중복을 빼고도 100개가 남게 넉넉히)
	private JsonNode screener(String exchange) throws Exception {
		String body = "{\"size\":160,\"offset\":0,\"sortField\":\"intradaymarketcap\",\"sortType\":\"DESC\",\"quoteType\":\"EQUITY\","
				+ "\"query\":{\"operator\":\"AND\",\"operands\":[{\"operator\":\"eq\",\"operands\":[\"exchange\",\"" + exchange + "\"]}]}}";
		if (yahooCrumb == null) refreshCrumb();
		String text;
		try {
			text = postScreener(body);
		} catch (Exception e) {
			if (!isAuthError(e)) throw e; // 429(너무 자주) · 5xx 에 crumb 를 다시 받으며 또 부르면 더 막힌다
			refreshCrumb(); // crumb 가 만료됐을 수 있어 한 번만 다시 받는다
			text = postScreener(body);
		}
		return mapper.readTree(text).path("finance").path("result").path(0).path("quotes");
	}

	private String postScreener(String body) throws Exception {
		URL url = new URL(String.format(SCREENER_URL, java.net.URLEncoder.encode(yahooCrumb, "UTF-8")));
		scrapeGuard.before(url.getHost());
		HttpURLConnection conn = (HttpURLConnection) url.openConnection();
		try {
			conn.setRequestMethod("POST");
			conn.setDoOutput(true);
			conn.setRequestProperty("User-Agent", UA);
			conn.setRequestProperty("Cookie", yahooCookie);
			conn.setRequestProperty("Content-Type", "application/json");
			conn.setConnectTimeout(10000);
			conn.setReadTimeout(10000);
			try (java.io.OutputStream out = conn.getOutputStream()) {
				out.write(body.getBytes(StandardCharsets.UTF_8));
			}
			int code = conn.getResponseCode();
			scrapeGuard.after(url.getHost(), code);
			if (code != 200) throw new Exception("HTTP " + code + " screener");
			try (InputStream in = conn.getInputStream()) {
				java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
				byte[] b = new byte[8192];
				int n;
				while ((n = in.read(b)) > 0) buf.write(b, 0, n);
				return new String(buf.toByteArray(), StandardCharsets.UTF_8);
			}
		} finally {
			conn.disconnect();
		}
	}

	private JsonNode quote(List<String> symbols) throws Exception {
		Map<String, String> headers = new HashMap<>();
		headers.put("Cookie", yahooCookie);
		String url = String.format(QUOTE_URL, String.join(",", symbols), java.net.URLEncoder.encode(yahooCrumb, "UTF-8"));
		return mapper.readTree(getText(url, headers, 10000));
	}

	// fc.yahoo.com 이 주는 쿠키로 crumb 를 받는다 (fc.yahoo.com 은 404 를 주지만 쿠키는 준다)
	private synchronized void refreshCrumb() throws Exception {
		scrapeGuard.before("fc.yahoo.com");
		HttpURLConnection conn = (HttpURLConnection) new URL("https://fc.yahoo.com").openConnection();
		StringBuilder cookie = new StringBuilder();
		try {
			conn.setRequestProperty("User-Agent", UA);
			conn.setConnectTimeout(8000);
			conn.setReadTimeout(8000);
			conn.setInstanceFollowRedirects(false);
			conn.getResponseCode();
			List<String> set = conn.getHeaderFields().get("Set-Cookie");
			if (set != null) {
				for (String c : set) {
					if (cookie.length() > 0) cookie.append("; ");
					cookie.append(c.split(";", 2)[0]);
				}
			}
		} finally {
			conn.disconnect();
		}
		if (cookie.length() == 0) throw new Exception("Yahoo 쿠키를 못 받음");
		Map<String, String> headers = new HashMap<>();
		headers.put("Cookie", cookie.toString());
		String crumb = getText("https://query2.finance.yahoo.com/v1/test/getcrumb", headers, 8000).trim();
		if (crumb.isEmpty() || crumb.startsWith("{") || crumb.startsWith("<")) throw new Exception("Yahoo crumb 를 못 받음");
		yahooCookie = cookie.toString();
		yahooCrumb = crumb;
	}

	// ───────────────────────── 등락 미니 차트 (Yahoo spark) ─────────────────────────

	private static final String SPARK_URL = "https://query1.finance.yahoo.com/v7/finance/spark?symbols=%s&range=%s&interval=%s";
	private static final int SPARK_BATCH = 20; // spark 는 한 번에 20종목까지
	// 응답의 spark 키 → { range, interval, 종목별 캐시 초 }. 3개월은 일별, 1년은 주간, 10년은 월간 (화면이 3년 · 5년은 10년치 뒤쪽을 잘라 쓴다).
	// 종목별로 캐시해서 여러 탭(전 세계 · S&P 500 · 뉴욕 · 나스닥)에 같이 나오는 종목은 한 번만 받는다.
	// 3개월 · 1년은 등락률 글자도 이 값으로 계산해서 1시간, 10년(월간)은 천천히 바뀌어 12시간
	private static final String[][] SPARK_RANGES = {
			{ "3mo", "3mo", "1d", "3600" }, { "1y", "1y", "1wk", "3600" }, { "10y", "10y", "1mo", "43200" } };
	private static final String SPARK_CACHE_KEY = "cache:spark:v1:"; // + 키 + ":" + 티커

	/**
	 * 종목마다 spark: { "3mo": 일별 종가, "1y": 주간 종가, "10y": 월간 종가 }. 첫 값 = 100 으로 맞춘 비율 (유효숫자 4자리).
	 * 통화가 달라도 모양만 그리면 되니 비율로 보낸다. 상장한 지 얼마 안 된 종목은 그 기간만. 못 받으면 그 키가 없다
	 */
	private void attachSparks(List<Map<String, Object>> rows) {
		for (Map<String, Object> r : rows) r.put("spark", new LinkedHashMap<String, Object>());
		for (String[] range : SPARK_RANGES) attachSparks(rows, range[0], range[1], range[2], Long.parseLong(range[3]));
	}

	// 프론트 '주요 ETF' 탭에 나오는 ETF (국내는 Yahoo 티커 <종목코드>.KS). 아무 티커나 받지 않게 목록을 여기 둔다
	private static final List<String> ETF_SYMBOLS = Arrays.asList(
			"360750.KS", "379800.KS", "133690.KS", "379810.KS", "418660.KS", "458730.KS", "VOO", "IVV", "SPY", "QQQ", "QQQM", "QLD", "SCHD", "DIVO", "JEPI", "JEPQ",
			"069500.KS", "102110.KS", "498400.KS", "441640.KS", "459580.KS", "488770.KS", "0046A0.KS", "476760.KS", "438080.KS",
			"0273T0.KS", "475720.KS", "438100.KS");

	/**
	 * 주요 ETF 미니 차트: { 티커: { "3mo": [...], "1y": [...], "10y": [...] } }. 시가총액 탭과 같은 종목별 캐시를 쓴다
	 */
	private static final String ETF_CACHE_KEY = "cache:etf_spark:v3";        // 응답 전체 (30분). 종목을 바꾸면 버전을 올려 배포 즉시 반영
	private static final String ETF_BACKUP_KEY = "cache:etf_spark:backup:v1"; // 마지막으로 다 받은 응답 (7일)
	private static final String ETF_FAIL_KEY = "cache:etf_spark:fail";        // 일부라도 못 받으면 5분 동안 Yahoo 를 다시 부르지 않는다

	/**
	 * 응답 전체를 Redis 에 캐시하고, 비었을 때 몰린 요청은 한 요청만 Yahoo 로 보낸다.
	 * 못 받은 종목이 있으면 5분 쉬는 동안 받은 만큼(없으면 마지막 백업)을 준다 → 막히거나 실패해도 Yahoo 를 연달아 두드리지 않는다
	 */
	@SuppressWarnings("unchecked")
	public Map<String, Object> getEtfSparks() throws Exception {
		String cached = commonUtil.getCache(ETF_CACHE_KEY);
		if (cached != null) return mapper.readValue(cached, Map.class);
		synchronized (commonUtil.lockFor(ETF_CACHE_KEY)) {
			cached = commonUtil.getCache(ETF_CACHE_KEY);
			if (cached != null) return mapper.readValue(cached, Map.class);
			String backup = commonUtil.getCache(ETF_BACKUP_KEY);
			if (commonUtil.getCache(ETF_FAIL_KEY) != null) {
				return backup != null ? mapper.readValue(backup, Map.class) : Collections.singletonMap("sparks", Collections.emptyMap());
			}
			Map<String, Object> result = buildEtfSparks();
			Map<String, Object> sparks = (Map<String, Object>) result.get("sparks");
			int complete = 0;
			for (Object s : sparks.values()) if (((Map<String, Object>) s).size() == SPARK_RANGES.length) complete++;
			String json = mapper.writeValueAsString(result);
			if (complete == sparks.size()) {
				commonUtil.setCache(ETF_CACHE_KEY, json, CACHE_SECONDS);
				commonUtil.setCache(ETF_BACKUP_KEY, json, BACKUP_SECONDS);
				return result;
			}
			log.warn("ETF 미니 차트 일부를 못 받음 ({}/{}, {}초 쉼)", complete, sparks.size(), FAIL_COOLDOWN_SECONDS);
			commonUtil.setCache(ETF_FAIL_KEY, "1", FAIL_COOLDOWN_SECONDS);
			if (complete == 0 && backup != null) return mapper.readValue(backup, Map.class);
			// 못 받은 종목 · 기간은 마지막으로 다 받은 응답(백업)으로 채운다: 막혀도 빈 차트가 드문드문 생기지 않게
			if (backup != null) {
				Map<String, Object> old = (Map<String, Object>) mapper.readValue(backup, Map.class).get("sparks");
				if (old != null) {
					for (Map.Entry<String, Object> e : sparks.entrySet()) {
						Object o = old.get(e.getKey());
						if (o instanceof Map) ((Map<String, Object>) o).forEach(((Map<String, Object>) e.getValue())::putIfAbsent);
					}
				}
				json = mapper.writeValueAsString(result);
			}
			commonUtil.setCache(ETF_CACHE_KEY, json, FAIL_COOLDOWN_SECONDS); // 받은 만큼은 5분 동안 그대로 준다
			return result;
		}
	}

	// ───────────────────────── 실시간 (마지막 거래일): 주요 ETF · 시가총액 ─────────────────────────

	private static final String LIVE_KEY = "cache:live:v1:";     // + etf · 시가총액 탭 이름
	private static final long LIVE_CLOSED_SECONDS = 5 * 60;      // 열린 장이 하나도 없을 때
	private static final long LIVE_BACKUP_SECONDS = 60 * 60;     // 못 받을 때 보여줄 마지막 값. '실시간'이라 오래된 값은 주지 않는다

	public Map<String, Object> getEtfLive() throws Exception {
		return live("etf", ETF_SYMBOLS, "5m", 60);
	}

	/** 시가총액 탭. Yahoo 를 한 번에 100종목은 5번, S&P 500 은 25번 불러서 ETF(2번)보다 오래 캐시한다 */
	@SuppressWarnings("unchecked")
	public Map<String, Object> getMarketCapLive(String market) throws Exception {
		Map<String, Object> cap = getMarketCap(market); // 종목 목록 (30분 캐시)
		List<String> symbols = new ArrayList<>();
		for (Map<String, Object> c : (List<Map<String, Object>>) cap.get("companies")) symbols.add((String) c.get("symbol"));
		return live((String) cap.get("market"), symbols, "15m", symbols.size() > 200 ? 5 * 60 : 2 * 60);
	}

	/**
	 * { live, updatedAt, sparks: { 티커: { points, pct, progress } } }. points: 전일 종가 = 100, pct: 전일 종가 대비 %,
	 * progress: 정규장이 얼마나 지났나(0~1, 마감 뒤에는 1). 종목마다 자기 나라 장의 마지막 거래일이다.
	 * 한 종목도 못 받으면 캐시 시간만큼 쉬면서 마지막 값(1시간 안)을 준다
	 */
	@SuppressWarnings("unchecked")
	private Map<String, Object> live(String name, List<String> symbols, String interval, long liveSeconds) throws Exception {
		String key = LIVE_KEY + name;
		String cached = commonUtil.getCache(key);
		if (cached != null) return mapper.readValue(cached, Map.class);
		synchronized (commonUtil.lockFor(key)) {
			cached = commonUtil.getCache(key);
			if (cached != null) return mapper.readValue(cached, Map.class);
			Map<String, Object> sparks = new java.util.concurrent.ConcurrentHashMap<>();
			java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean();
			java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(6);
			try {
				List<java.util.concurrent.Callable<Void>> jobs = new ArrayList<>();
				for (int i = 0; i < symbols.size(); i += SPARK_BATCH) {
					List<String> batch = symbols.subList(i, Math.min(i + SPARK_BATCH, symbols.size()));
					jobs.add(() -> {
						try {
							String q = java.net.URLEncoder.encode(String.join(",", batch), "UTF-8");
							JsonNode result = mapper.readTree(getText(String.format(SPARK_URL, q, "1d", interval), Collections.emptyMap(), 8000))
									.path("spark").path("result");
							for (JsonNode s : result) if (putLive(sparks, s.path("symbol").asText(), s.path("response").path(0))) open.set(true);
						} catch (Exception e) {
							log.warn("실시간을 못 받음 ({} {}~): {}", name, batch.get(0), e.getMessage());
						}
						return null;
					});
				}
				pool.invokeAll(jobs, 30, java.util.concurrent.TimeUnit.SECONDS);
			} finally {
				pool.shutdownNow();
			}
			String backup = commonUtil.getCache(key + ":last");
			if (sparks.isEmpty() && backup != null) {
				commonUtil.setCache(key, backup, liveSeconds);
				return mapper.readValue(backup, Map.class);
			}
			// Yahoo 에 원래 없는 종목이 있을 수 있어 90% 넘게 받으면 다 받은 것으로 본다
			boolean complete = sparks.size() >= symbols.size() * 0.9;
			if (backup != null) ((Map<String, Object>) mapper.readValue(backup, Map.class).get("sparks")).forEach(sparks::putIfAbsent);
			Map<String, Object> result = new LinkedHashMap<>();
			result.put("live", open.get());
			result.put("updatedAt", Instant.now().toString());
			result.put("sparks", new HashMap<>(sparks));
			String json = mapper.writeValueAsString(result);
			commonUtil.setCache(key, json, open.get() || !complete ? liveSeconds : Math.max(liveSeconds, LIVE_CLOSED_SECONDS));
			if (complete) commonUtil.setCache(key + ":last", json, LIVE_BACKUP_SECONDS);
			return result;
		}
	}

	/** 한 종목을 sparks 에 넣고, 그 종목의 장이 지금 열려 있는지 돌려준다. 값이 없으면 넣지 않는다 */
	private static boolean putLive(Map<String, Object> sparks, String symbol, JsonNode r) {
		JsonNode meta = r.path("meta");
		double prev = meta.path("previousClose").asDouble(meta.path("chartPreviousClose").asDouble(0));
		double price = meta.path("regularMarketPrice").asDouble(0);
		if (prev <= 0 || price <= 0) return false;
		List<Double> points = new ArrayList<>();
		for (JsonNode c : r.path("indicators").path("quote").path(0).path("close")) {
			if (c.isNumber() && c.asDouble() > 0) points.add(Math.round(c.asDouble() / prev * 10000) / 100.0);
		}
		double last = Math.round(price / prev * 10000) / 100.0;
		points.add(last); // 현재가 (마감 뒤에는 종가: 5분봉에는 마감 동시호가가 빠진다)

		JsonNode regular = meta.path("currentTradingPeriod").path("regular");
		long start = regular.path("start").asLong(0);
		long end = regular.path("end").asLong(0);
		long at = meta.path("regularMarketTime").asLong(0);
		// 장 시작 전에는 다음 장 시간이 오기도 한다 → 마지막 체결이 그보다 앞이면 지난 거래일 전체
		double progress = end <= start || at < start ? 1 : Math.max(0.02, Math.min(1, (at - start) / (double) (end - start)));
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("points", points);
		m.put("pct", Math.round((price / prev - 1) * 10000) / 100.0);
		m.put("progress", Math.round(progress * 1000) / 1000.0);
		sparks.put(symbol, m);
		long now = Instant.now().getEpochSecond();
		return now >= start && now < end + 45 * 60; // 야후는 한국 장 마감을 15:00 으로 주고 체결도 늦게 와서 넉넉히
	}

	// ───────────────────────── 주요 ETF 분배율 (네이버 증권) ─────────────────────────
	// 최근 12개월 분배금 ÷ 현재가 (%). 국내는 integration 의 etfKeyIndicator.dividendYieldTtm,
	// 미국은 해외주식 basic 의 dividendYieldRatio. 키는 화면과 같은 Yahoo 티커, 값은 네이버 코드
	private static final Map<String, String> ETF_NAVER = new LinkedHashMap<>();
	static {
		for (String s : ETF_SYMBOLS) ETF_NAVER.put(s, s.endsWith(".KS") ? s.substring(0, s.length() - 3) : s);
		ETF_NAVER.put("QQQ", "QQQ.O");
		ETF_NAVER.put("QQQM", "QQQM.O");
		ETF_NAVER.put("SCHD", "SCHD.K");
		ETF_NAVER.put("DIVO", "DIVO.K");
		ETF_NAVER.put("JEPI", "JEPI.K");
		ETF_NAVER.put("JEPQ", "JEPQ.O");
	}
	private static final String NAVER_WORLD_BASIC_URL = "https://api.stock.naver.com/stock/%s/basic";
	private static final String ETF_DIV_KEY = "cache:etf_dividend:v2";            // 응답 전체 (하루: 분배율은 하루에 거의 안 바뀐다)
	private static final String ETF_DIV_BACKUP_KEY = "cache:etf_dividend:backup:v1"; // 마지막으로 다 받은 응답 (7일)
	private static final String ETF_DIV_FAIL_KEY = "cache:etf_dividend:fail";     // 일부라도 못 받으면 30분 동안 네이버를 다시 부르지 않는다
	private static final long ETF_DIV_SECONDS = 24 * 60 * 60;
	private static final long ETF_DIV_FAIL_SECONDS = 30 * 60;

	/**
	 * { yields: { 티커: 분배율(%) } }. 캐시 · 잠금 · 실패 쉼은 미니 차트와 같다 (네이버는 종목마다 한 번씩, 하루 한 번 25번 남짓)
	 */
	@SuppressWarnings("unchecked")
	public Map<String, Object> getEtfDividends() throws Exception {
		String cached = commonUtil.getCache(ETF_DIV_KEY);
		if (cached != null) return mapper.readValue(cached, Map.class);
		synchronized (commonUtil.lockFor(ETF_DIV_KEY)) {
			cached = commonUtil.getCache(ETF_DIV_KEY);
			if (cached != null) return mapper.readValue(cached, Map.class);
			String backup = commonUtil.getCache(ETF_DIV_BACKUP_KEY);
			if (commonUtil.getCache(ETF_DIV_FAIL_KEY) != null) {
				return backup != null ? mapper.readValue(backup, Map.class) : Collections.singletonMap("yields", Collections.emptyMap());
			}
			Map<String, Object> yields = new LinkedHashMap<>();
			for (Map.Entry<String, String> e : ETF_NAVER.entrySet()) {
				try {
					Double v = e.getKey().endsWith(".KS") ? naverKrYield(e.getValue()) : naverUsYield(e.getValue());
					if (v != null) yields.put(e.getKey(), v);
					Thread.sleep(150); // 네이버에 한꺼번에 몰리지 않게
				} catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					break;
				} catch (Exception ex) {
					log.warn("ETF 분배율을 못 받음 ({}): {}", e.getKey(), ex.getMessage());
				}
			}
			Map<String, Object> result = new LinkedHashMap<>();
			result.put("yields", yields);
			String json = mapper.writeValueAsString(result);
			if (yields.size() == ETF_NAVER.size()) {
				commonUtil.setCache(ETF_DIV_KEY, json, ETF_DIV_SECONDS);
				commonUtil.setCache(ETF_DIV_BACKUP_KEY, json, BACKUP_SECONDS);
				return result;
			}
			log.warn("ETF 분배율 일부를 못 받음 ({}/{}, {}초 쉼)", yields.size(), ETF_NAVER.size(), ETF_DIV_FAIL_SECONDS);
			commonUtil.setCache(ETF_DIV_FAIL_KEY, "1", ETF_DIV_FAIL_SECONDS);
			if (backup != null) {
				// 못 받은 종목은 백업 값으로 채운다
				Map<String, Object> old = (Map<String, Object>) mapper.readValue(backup, Map.class).get("yields");
				if (old != null) for (Map.Entry<String, Object> o : old.entrySet()) yields.putIfAbsent(o.getKey(), o.getValue());
				json = mapper.writeValueAsString(result);
			}
			commonUtil.setCache(ETF_DIV_KEY, json, ETF_DIV_FAIL_SECONDS);
			return result;
		}
	}

	private Double naverKrYield(String code) throws Exception {
		JsonNode v = mapper.readTree(getText(String.format(NAVER_STOCK_URL, code), Collections.emptyMap(), 8000))
				.path("etfKeyIndicator").path("dividendYieldTtm");
		return v.isNumber() ? v.asDouble() : null;
	}

	private Double naverUsYield(String code) throws Exception {
		JsonNode root = mapper.readTree(getText(String.format(NAVER_WORLD_BASIC_URL, code), Collections.emptyMap(), 8000));
		for (JsonNode t : root.path("stockItemTotalInfos")) {
			if (!"dividendYieldRatio".equals(t.path("code").asText())) continue;
			String s = t.path("value").asText().replace("%", "").replace(",", "").trim();
			try {
				return Double.parseDouble(s);
			} catch (NumberFormatException e) {
				return null; // N/A
			}
		}
		return null;
	}

	private Map<String, Object> buildEtfSparks() {
		List<Map<String, Object>> rows = new ArrayList<>();
		for (String symbol : ETF_SYMBOLS) {
			Map<String, Object> r = new HashMap<>();
			r.put("symbol", symbol);
			rows.add(r);
		}
		attachSparks(rows);
		Map<String, Object> sparks = new LinkedHashMap<>();
		for (Map<String, Object> r : rows) sparks.put((String) r.get("symbol"), r.get("spark"));
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("sparks", sparks);
		return result;
	}

	// 짧은 기간은 움직임이 작아(파킹형 ETF 는 3개월에 0.7%) 유효숫자 4자리로는 뭉개진다 → 소수 둘째 자리까지
	private static double sparkRatio(double v, String range) {
		return "3mo".equals(range) ? Math.round(v * 100) / 100.0 : sig4(v);
	}

	private static double sig4(double v) {
		if (v == 0) return 0;
		double scale = Math.pow(10, 3 - Math.floor(Math.log10(Math.abs(v))));
		return Math.round(v * scale) / scale;
	}

	@SuppressWarnings("unchecked")
	private void attachSparks(List<Map<String, Object>> rows, String key, String range, String interval, long cacheSeconds) {
		Map<String, Map<String, Object>> bySymbol = new HashMap<>();
		List<String> symbols = new ArrayList<>(); // 캐시에 없어 새로 받을 종목만
		for (Map<String, Object> r : rows) {
			String symbol = (String) r.get("symbol");
			bySymbol.put(symbol, r);
			String hit = commonUtil.getCache(SPARK_CACHE_KEY + key + ":" + symbol);
			if (hit != null) {
				try {
					((Map<String, Object>) r.get("spark")).put(key, mapper.readValue(hit, List.class));
					continue;
				} catch (Exception e) {
					// 깨졌으면 새로 받는다
				}
			}
			symbols.add(symbol);
		}
		if (symbols.isEmpty()) return;
		// 20종목씩 묶어 6개를 동시에 (S&P 500 은 묶음이 25개). 묶음마다 다른 종목이라 서로 겹쳐 쓰지 않는다
		java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(6);
		List<java.util.concurrent.Future<?>> jobs = new ArrayList<>();
		for (int i = 0; i < symbols.size(); i += SPARK_BATCH) {
			List<String> batch = symbols.subList(i, Math.min(i + SPARK_BATCH, symbols.size()));
			jobs.add(pool.submit(() -> sparkBatch(batch, bySymbol, key, range, interval, cacheSeconds)));
		}
		try {
			for (java.util.concurrent.Future<?> j : jobs) {
				try {
					j.get(30, java.util.concurrent.TimeUnit.SECONDS);
				} catch (Exception e) {
					j.cancel(true); // 늦으면 그 묶음만 차트 없이
				}
			}
		} finally {
			pool.shutdownNow();
		}
		// Yahoo 에 기록이 없는 국내 종목(예: RISE 200위클리커버드콜은 Yahoo 에 1주치뿐)은 네이버 시세로 채운다
		for (String symbol : symbols) {
			Map<String, Object> spark = (Map<String, Object>) bySymbol.get(symbol).get("spark");
			if (!symbol.endsWith(".KS") || spark.containsKey(key)) continue;
			try {
				List<Double> points = naverSpark(symbol.substring(0, symbol.length() - 3), range, interval);
				if (points.isEmpty()) continue;
				// 막 상장해 값이 하나뿐이어도 넣는다: 화면은 '–' 로 보이고, ETF 응답이 '일부 실패'로 남아 계속 다시 받지 않게
				spark.put(key, points);
				commonUtil.setCache(SPARK_CACHE_KEY + key + ":" + symbol, mapper.writeValueAsString(points), cacheSeconds);
			} catch (Exception e) {
				log.warn("미니 차트를 네이버에서도 못 받음 ({} {}): {}", key, symbol, e.getMessage());
			}
		}
	}

	// 네이버 증권 시세 (국내 종목). timeframe: day · week · month. 응답은 [['날짜','시가','고가','저가','종가',...], ["20240308", 6253, ...], ...]
	private static final String NAVER_CHART_URL = "https://fchart.stock.naver.com/siseJson.nhn?symbol=%s&requestType=1&startTime=%s&endTime=%s&timeframe=%s";
	private static final java.util.regex.Pattern NAVER_CHART_ROW =
			java.util.regex.Pattern.compile("\\[\\s*\"(\\d{8})\"\\s*,\\s*[\\d.]+\\s*,\\s*[\\d.]+\\s*,\\s*[\\d.]+\\s*,\\s*([\\d.]+)");

	/** Yahoo spark 와 같은 모양: range(3mo · 1y · 10y) 동안 interval(1d · 1wk · 1mo) 종가, 첫 값 = 100 */
	private List<Double> naverSpark(String code, String range, String interval) throws Exception {
		java.time.LocalDate end = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
		java.time.LocalDate start = range.endsWith("mo")
				? end.minusMonths(Integer.parseInt(range.replace("mo", ""))) : end.minusYears(Integer.parseInt(range.replace("y", "")));
		java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.BASIC_ISO_DATE;
		String timeframe = "1mo".equals(interval) ? "month" : "1wk".equals(interval) ? "week" : "day";
		String body = getText(String.format(NAVER_CHART_URL, code, start.format(f), end.format(f), timeframe), Collections.emptyMap(), 8000);
		List<Double> points = new ArrayList<>();
		Double first = null;
		java.util.regex.Matcher m = NAVER_CHART_ROW.matcher(body);
		while (m.find()) {
			double c = Double.parseDouble(m.group(2));
			if (c <= 0) continue;
			if (first == null) first = c;
			points.add(sparkRatio(c / first * 100, range));
		}
		return points;
	}

	@SuppressWarnings("unchecked")
	private void sparkBatch(List<String> batch, Map<String, Map<String, Object>> bySymbol, String key, String range, String interval, long cacheSeconds) {
		{
			try {
				StringBuilder q = new StringBuilder();
				for (String s : batch) {
					if (q.length() > 0) q.append(',');
					q.append(java.net.URLEncoder.encode(s, "UTF-8"));
				}
				JsonNode result = mapper.readTree(getText(String.format(SPARK_URL, q, range, interval), Collections.emptyMap(), 10000))
						.path("spark").path("result");
				for (JsonNode s : result) {
					Map<String, Object> r = bySymbol.get(s.path("symbol").asText());
					if (r == null) continue;
					List<Double> points = new ArrayList<>();
					Double first = null;
					for (JsonNode c : s.path("response").path(0).path("indicators").path("quote").path(0).path("close")) {
						if (!c.isNumber() || c.asDouble() <= 0) continue;
						if (first == null) first = c.asDouble();
						points.add(sparkRatio(c.asDouble() / first * 100, range));
					}
					if (points.size() >= 2) {
						((Map<String, Object>) r.get("spark")).put(key, points);
						commonUtil.setCache(SPARK_CACHE_KEY + key + ":" + s.path("symbol").asText(), mapper.writeValueAsString(points), cacheSeconds);
					}
				}
			} catch (Exception e) {
				log.warn("미니 차트를 못 받음 ({} {}~): {}", key, batch.get(0), e.getMessage());
			}
		}
	}

	// ───────────────────────── 공통 ─────────────────────────

	// 모든 외부 호출은 ScrapeGuard 를 거친다: 사이트별 분당 상한, 막히면(429 · 403) 그 사이트 전체 쉬기 (Redis)
	private String getText(String address, Map<String, String> headers, int timeoutMs) throws Exception {
		URL url = new URL(address);
		scrapeGuard.before(url.getHost());
		HttpURLConnection conn = (HttpURLConnection) url.openConnection();
		try {
			conn.setRequestMethod("GET");
			conn.setRequestProperty("User-Agent", UA);
			for (Map.Entry<String, String> h : headers.entrySet()) conn.setRequestProperty(h.getKey(), h.getValue());
			conn.setConnectTimeout(timeoutMs);
			conn.setReadTimeout(timeoutMs);
			int code = conn.getResponseCode();
			scrapeGuard.after(url.getHost(), code);
			if (code != 200) throw new Exception("HTTP " + code + " " + address.replaceAll("[?].*", ""));
			try (InputStream in = conn.getInputStream();
				 BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
				StringBuilder sb = new StringBuilder();
				char[] buf = new char[8192];
				int n;
				while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
				return sb.toString();
			}
		} finally {
			conn.disconnect();
		}
	}
}
