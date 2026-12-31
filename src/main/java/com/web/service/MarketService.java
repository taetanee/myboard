package com.web.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.web.common.util.CommonUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.ZoneOffset;
import java.util.*;

/**
 * 시장 심리 페이지(/market-sentiment)용 데이터: VIX, CNN 공포탐욕지수, 나스닥 · S&P 500 MDD(고점 대비 하락률)
 * - VIX 현재값: getVixIndex() (5분 캐시), VIX 추이 · 나스닥 · S&P 500: Yahoo Finance 일봉
 * - 공포탐욕지수: CNN Fear & Greed
 * 결과는 Redis 에 10분 캐시한다.
 * 차단 방지: 일봉 전체 기록은 Redis 에 두고 하루 한 번만 다시 받는다(그 사이엔 최근 한 달만),
 * 사이트별 분당 호출 상한과 막힘(429 · 403) 때 사이트 전체 쉬기도 Redis 로 지킨다 (getJson)
 */
@Service
@Slf4j
public class MarketService {

	// 응답 형식을 바꾸면 버전을 올린다 (예전 형식 캐시가 남아 새 화면이 깨지지 않게)
	private static final String CACHE_KEY = "cache:market_sentiment:v8";
	private static final String FEAR_GREED_BACKUP_KEY = "cache:fear_greed_last"; // CNN 이 막혔을 때 쓸 마지막 값
	private static final long CACHE_SECONDS = 10 * 60;
	private static final long BACKUP_SECONDS = 7 * 24 * 60 * 60;
	private static final int HISTORY_YEARS = 30;     // 화면에 내려주는 기간
	private static final int DAILY_DAYS = 5 * 252;   // 최근 5년은 매일, 그 전은 5거래일마다 하나만 (응답 크기 줄이기)

	private static final String YAHOO_URL = "https://query1.finance.yahoo.com/v8/finance/chart/%s?period1=0&period2=9999999999&interval=1d";
	private static final String CNN_URL = "https://production.dataviz.cnn.io/index/fearandgreed/graphdata";

	private final ObjectMapper mapper = new ObjectMapper();

	@Autowired
	private CommonUtil commonUtil;

	@Autowired
	private com.web.common.util.ScrapeGuard scrapeGuard;

	public Map<String, Object> getMarketSentiment() throws Exception {
		// 가져온 뒤 미국 장이 열렸거나 닫혔으면 10분이 안 지났어도 새로 받는다
		return loadGuarded(CACHE_KEY, hit -> !staleSinceMarketEdge(hit.get("updatedAt")), this::build, result -> {
			// 장이 열린 지 30분 안인데 야후가 아직 오늘 봉을 안 줬으면 1분만 캐시해서 곧 다시 받는다
			// (30분이 지나도 없으면 휴장일이라 보고 평소대로 10분)
			boolean waitingToday = sessionDateIfOpen().map(d -> d.compareTo((String) result.get("asOf")) > 0).orElse(false);
			return waitingToday && minutesSinceOpen() < 30 ? STALE_RETRY_SECONDS : CACHE_SECONDS;
		});
	}

	// ───────────────────────── 캐시 · 차단 방지 공통 ─────────────────────────

	private static final long FAIL_COOLDOWN_SECONDS = 2 * 60; // 받다가 실패하면 이만큼은 다시 시도하지 않고 예비값을 준다

	private interface Builder { Map<String, Object> build() throws Exception; }

	@SuppressWarnings("unchecked")
	private Map<String, Object> readCache(String key) {
		try {
			String c = commonUtil.getCache(key);
			return c == null ? null : mapper.readValue(c, Map.class);
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * 캐시가 있고 fresh 면 그대로. 없으면 한 요청만(키별 잠금) 새로 받아 ttl 초 캐시하고, 마지막 성공값을 key:last 에 7일 둔다.
	 * 실패하면 key:fail 을 2분 걸어 그동안은 외부 사이트를 다시 부르지 않고 마지막 성공값을 준다 (막혔을 때 계속 두드리지 않게)
	 */
	private Map<String, Object> loadGuarded(String key, java.util.function.Predicate<Map<String, Object>> fresh, Builder builder,
											java.util.function.ToLongFunction<Map<String, Object>> ttl) throws Exception {
		Map<String, Object> hit = readCache(key);
		if (hit != null && fresh.test(hit)) return hit;
		synchronized (commonUtil.lockFor(key)) {
			hit = readCache(key); // 기다리는 동안 앞 요청이 새로 받아 뒀을 수 있다
			if (hit != null && fresh.test(hit)) return hit;
			Map<String, Object> backup = hit != null ? hit : readCache(key + ":last");
			if (commonUtil.getCache(key + ":fail") != null) {
				if (backup != null) return backup;
				throw new Exception("데이터를 불러오지 못했어요. 잠시 후 다시 시도해 주세요.");
			}
			try {
				Map<String, Object> result = builder.build();
				String json = mapper.writeValueAsString(result);
				commonUtil.setCache(key, json, ttl.applyAsLong(result));
				// 일부만 받은 결과(partial)는 예비값으로 남기지 않는다: 막혔을 때 빈 칸 섞인 값을 며칠씩 보여주지 않게
				if (!Boolean.TRUE.equals(result.get("partial"))) commonUtil.setCache(key + ":last", json, BACKUP_SECONDS);
				return result;
			} catch (Exception e) {
				log.warn("[market] {} 를 못 받음 ({}초 쉼): {}", key, FAIL_COOLDOWN_SECONDS, e.getMessage());
				commonUtil.setCache(key + ":fail", "1", FAIL_COOLDOWN_SECONDS);
				if (backup != null) return backup;
				throw e;
			}
		}
	}

	// ───────────────────────── 캐시 신선도: 미국 장 시작 · 마감 ─────────────────────────

	private static final ZoneId NEW_YORK = ZoneId.of("America/New_York"); // 서머타임은 ZoneId 가 알아서 맞춘다
	// 정규장 시작 9:30, 마감 16:00 (종가가 확정되도록 15분 여유)
	private static final LocalTime[] MARKET_EDGES = { LocalTime.of(16, 15), LocalTime.of(9, 30) }; // 늦은 것부터

	/**
	 * fetchedAt(Instant 문자열) 이후에 미국 장이 열리거나 닫혔으면 true: 캐시를 버리고 다시 받아야 한다.
	 * 평일만 본다 (휴장일에는 한 번 더 받을 뿐이라 따로 빼지 않는다). 값이 없거나 이상하면 낡은 것으로 본다.
	 */
	static boolean staleSinceMarketEdge(Object fetchedAt) {
		return staleSinceMarketEdge(fetchedAt, Instant.now());
	}

	static boolean staleSinceMarketEdge(Object fetchedAt, Instant now) {
		Instant at;
		try {
			at = Instant.parse(String.valueOf(fetchedAt));
		} catch (Exception e) {
			return true;
		}
		LocalDate today = now.atZone(NEW_YORK).toLocalDate();
		// 지금 바로 전의 장 시작 · 마감 시각을 찾는다 (주말이면 금요일까지 거슬러 간다)
		for (int back = 0; back < 7; back++) {
			LocalDate d = today.minusDays(back);
			if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
			for (LocalTime t : MARKET_EDGES) {
				Instant edge = ZonedDateTime.of(d, t, NEW_YORK).toInstant();
				if (!edge.isAfter(now)) return at.isBefore(edge);
			}
		}
		return false;
	}

	private static final long STALE_RETRY_SECONDS = 60;

	// 지금 미국 정규장(평일 9:30 ~ 16:15 뉴욕 시각)이면 그날 날짜(YYYY-MM-DD), 아니면 비어 있음
	static Optional<String> sessionDateIfOpen() {
		ZonedDateTime ny = Instant.now().atZone(NEW_YORK);
		DayOfWeek dow = ny.getDayOfWeek();
		LocalTime t = ny.toLocalTime();
		boolean open = dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY
				&& !t.isBefore(MARKET_EDGES[1]) && t.isBefore(MARKET_EDGES[0]);
		return open ? Optional.of(ny.toLocalDate().toString()) : Optional.empty();
	}

	// 오늘(뉴욕) 장 시작 9:30 부터 지난 분 (장 전이면 음수)
	static long minutesSinceOpen() {
		ZonedDateTime ny = Instant.now().atZone(NEW_YORK);
		return ChronoUnit.MINUTES.between(ny.with(MARKET_EDGES[1]), ny);
	}

	// ───────────────────────── 조립 ─────────────────────────

	private Map<String, Object> build() throws Exception {
		Daily nasdaq = fetchDaily("^IXIC");
		Daily snp = fetchDaily("^GSPC");
		Daily vix = fetchDaily("^VIX");
		FearGreed fg = getFearGreed();

		Drawdown nasdaqDd = drawdownOf(nasdaq);
		Drawdown snpDd = drawdownOf(snp);

		// 나스닥 거래일에 VIX · S&P 500 값을 맞춘다 (빠진 날은 직전 값)
		Map<String, Double> vixByDate = byDate(vix);
		Map<String, Double> snpByDate = byDate(snp);
		Double lastVix = vix.closes.get(0);
		Double lastSnp = null, lastSnpDd = null;

		List<Map<String, Object>> crashes = crashesOf(snp, snpDd, CRASH_YEARS);
		Set<String> troughs = new HashSet<>(); // 급락 최저점 날은 솎지 않는다 (그래프 빨간 점 위치)
		for (Map<String, Object> c : crashes) troughs.add((String) c.get("trough"));

		int n = nasdaq.dates.size();
		String since = LocalDate.parse(nasdaq.dates.get(n - 1)).minusYears(HISTORY_YEARS).toString();
		List<Map<String, Object>> history = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			String date = nasdaq.dates.get(i);
			if (vixByDate.containsKey(date)) lastVix = vixByDate.get(date);
			if (snpByDate.containsKey(date)) { lastSnp = snpByDate.get(date); lastSnpDd = snpDd.byDate.get(date); }
			if (date.compareTo(since) < 0) continue;
			if (i < n - DAILY_DAYS && (n - 1 - i) % 5 != 0 && !troughs.contains(date)) continue;
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("date", date);
			row.put("nasdaq", nasdaq.closes.get(i));
			row.put("snp", lastSnp);
			row.put("vix", lastVix);
			row.put("drawdown", nasdaqDd.byDate.get(date));
			row.put("snpDrawdown", lastSnpDd);
			row.put("fearGreed", fg == null ? null : fg.byDate.get(date)); // CNN 기록이 없는 날은 비움
			history.add(row);
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("updatedAt", Instant.now().toString());
		result.put("asOf", nasdaq.dates.get(n - 1));
		result.put("vix", getVixIndex());
		result.put("nasdaq", nasdaq.summary());
		result.put("snp", snp.summary());
		result.put("fearGreed", fg == null ? null : fg.summary());
		result.put("drawdown", nasdaqDd.summary());    // 나스닥
		result.put("snpDrawdown", snpDd.summary());    // S&P 500
		result.put("snpCrashes", crashes); // 그래프 빨간 점
		result.put("history", history);
		return result;
	}

	// ───────────────────────── 수익률 페이지 (/market/returns) ─────────────────────────

	private static final String RETURNS_CACHE_KEY = "cache:market_returns:v7";
	private static final long RETURNS_CACHE_SECONDS = 60 * 60;
	private static final long RETURNS_PARTIAL_SECONDS = 5 * 60;
	private static final int RETURNS_CHART_YEARS = 30;      // 차트에 담을 햇수 (화면 기간: 3개월 ~ 30년)
	private static final int RETURNS_CHART_DAILY_YEARS = 3; // 이 안쪽은 매일, 더 오래된 건 5거래일마다 하나 (응답 크기 줄이기)

	/**
	 * S&P 500 · 나스닥 · 코스피 연도별 수익률(%) (배당 제외 지수 기준). 올해는 ytd: true (연초 대비)
	 * chart: 지수별 최근 30년 종가 [[날짜, 종가], ...] — 화면의 지수 차트. 최근 3년은 매일, 그 전은 5거래일마다
	 * 코스피는 못 받아도 미국 지수는 보여준다 (kospi 값만 null)
	 */
	public Map<String, Object> getMarketReturns() throws Exception {
		// 시장 심리처럼: 가져온 뒤 미국 장이 열렸거나 닫혔으면 1시간이 안 지났어도 새로 받는다
		// 코스피 · 다우(DIA)를 못 받아 비어 있으면(partial) 1시간 내내 빈 칸으로 두지 않게 5분만 캐시하고 다시 받는다
		return loadGuarded(RETURNS_CACHE_KEY, hit -> !staleSinceMarketEdge(hit.get("updatedAt")), this::buildReturns,
				result -> Boolean.TRUE.equals(result.get("partial")) ? RETURNS_PARTIAL_SECONDS : RETURNS_CACHE_SECONDS);
	}

	private Map<String, Object> buildReturns() throws Exception {
		Daily snp = fetchDaily("^GSPC");
		Daily nasdaq = fetchDaily("^IXIC");
		Daily kospi = null;
		try {
			kospi = fetchDaily("^KS11");
		} catch (Exception e) {
			log.warn("코스피를 못 받음: {}", e.getMessage());
		}
		// 다우존스 배당 재투자: 야후에는 다우 총수익지수(^DJITR) 기록이 없어서, 다우를 따라가는 DIA ETF 의 수정 종가로 본다
		// (1998년 상장, 연 보수 0.16% 가 빠진 값). 못 받아도 다른 지수는 보여준다
		Daily dowTr = null;
		try {
			dowTr = fetchDaily("DIA", true);
		} catch (Exception e) {
			log.warn("다우존스(DIA)를 못 받음: {}", e.getMessage());
		}

		Map<Integer, Double> snpYearly = yearlyOf(snp);
		Map<Integer, Double> nasdaqYearly = yearlyOf(nasdaq);
		Map<Integer, Double> kospiYearly = kospi == null ? Collections.emptyMap() : yearlyOf(kospi);
		Map<Integer, Double> nasdaq2xYearly = leveragedYearlyOf(nasdaq, 2, LEVERAGE_FEE);
		Map<Integer, Double> snp2xYearly = leveragedYearlyOf(snp, 2, SNP_LEVERAGE_FEE);
		Map<Integer, Double> dowTrYearly = dowTr == null ? Collections.emptyMap() : yearlyOf(dowTr);
		int thisYear = Integer.parseInt(snp.dates.get(snp.dates.size() - 1).substring(0, 4));
		TreeSet<Integer> years = new TreeSet<>(snpYearly.keySet());
		years.addAll(nasdaqYearly.keySet());
		years.addAll(kospiYearly.keySet());
		List<Map<String, Object>> yearly = new ArrayList<>();
		for (int y : years) {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("year", y);
			row.put("snp", snpYearly.get(y));
			row.put("nasdaq", nasdaqYearly.get(y));
			row.put("kospi", kospiYearly.get(y));
			row.put("nasdaq2x", nasdaq2xYearly.get(y)); // 수익률 계산기의 '나스닥 2배(QLD)'
			row.put("snp2x", snp2xYearly.get(y));       // 수익률 계산기의 'S&P500 2배(SSO)'
			row.put("dowTr", dowTrYearly.get(y));       // 수익률 계산기의 '다우존스(재투자)'
			row.put("ytd", y == thisYear);
			yearly.add(row);
		}

		LocalDate asOf = LocalDate.parse(snp.dates.get(snp.dates.size() - 1));
		String since = asOf.minusYears(RETURNS_CHART_YEARS).minusDays(7).toString();
		String dailySince = asOf.minusYears(RETURNS_CHART_DAILY_YEARS).minusDays(7).toString();
		Map<String, Object> chart = new LinkedHashMap<>();
		chart.put("snp", chartOf(snp, since, dailySince));
		chart.put("nasdaq", chartOf(nasdaq, since, dailySince));
		chart.put("kospi", kospi == null ? null : chartOf(kospi, since, dailySince));

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("updatedAt", Instant.now().toString());
		result.put("asOf", snp.dates.get(snp.dates.size() - 1));
		result.put("yearly", yearly);
		result.put("chart", chart);
		result.put("partial", kospi == null || dowTr == null); // 일부 지수를 못 받음 → 짧게 캐시
		return result;
	}

	// 차트 종가 [날짜, 종가]: since 이후. dailySince 전은 5거래일마다 하나 (마지막 날은 항상 넣는다)
	private static List<Object[]> chartOf(Daily d, String since, String dailySince) {
		List<Object[]> out = new ArrayList<>();
		int last = d.dates.size() - 1;
		for (int i = 0, k = 0; i <= last; i++) {
			String date = d.dates.get(i);
			if (date.compareTo(since) < 0) continue;
			boolean keep = date.compareTo(dailySince) >= 0 || k++ % 5 == 0 || i == last;
			if (keep) out.add(new Object[]{date, Math.round(d.closes.get(i) * 100) / 100.0});
		}
		return out;
	}

	// 연도별 수익률(%): 그해 마지막 종가 ÷ 전년도 마지막 종가. 전년도 연말 값이 없는 첫해(중간에 시작한 해)는 뺀다
	private static final double LEVERAGE_FEE = 0.0095; // 나스닥 2배 상품 연 보수 (QLD 0.95%)
	private static final double SNP_LEVERAGE_FEE = 0.0089; // S&P 500 2배 상품 연 보수 (SSO 0.89%)

	/**
	 * 매일 지수 등락의 leverage 배를 따라가는 상품(나스닥 2배 = QLD 같은)의 연도별 수익률(%).
	 * 그해 첫 거래일부터 날마다 (1 + 배수 × 그날 등락률) 을 곱하고, 연 보수를 거래일마다 나눠 뺀다.
	 * 전년도 연말 값이 없는 첫해는 뺀다 (yearlyOf 와 같게)
	 */
	private static Map<Integer, Double> leveragedYearlyOf(Daily d, double leverage, double fee) {
		Map<Integer, Double> growth = new TreeMap<>();
		double dailyFee = 1 - fee / 252;
		for (int i = 1; i < d.dates.size(); i++) {
			int y = Integer.parseInt(d.dates.get(i).substring(0, 4));
			int prevYear = Integer.parseInt(d.dates.get(i - 1).substring(0, 4));
			if (!growth.containsKey(y) && prevYear != y - 1 && prevYear != y) continue; // 기록이 해를 건너뛴 경우
			double r = d.closes.get(i) / d.closes.get(i - 1) - 1;
			growth.merge(y, Math.max(0, 1 + leverage * r) * dailyFee, (a, b) -> a * b);
		}
		int first = Integer.parseInt(d.dates.get(0).substring(0, 4));
		Map<Integer, Double> out = new TreeMap<>();
		for (Map.Entry<Integer, Double> e : growth.entrySet()) {
			if (e.getKey() > first) out.put(e.getKey(), (e.getValue() - 1) * 100);
		}
		return out;
	}

	private static Map<Integer, Double> yearlyOf(Daily d) {
		Map<Integer, Double> lastClose = new TreeMap<>();
		for (int i = 0; i < d.dates.size(); i++) lastClose.put(Integer.parseInt(d.dates.get(i).substring(0, 4)), d.closes.get(i));
		Map<Integer, Double> r = new TreeMap<>();
		for (Map.Entry<Integer, Double> e : lastClose.entrySet()) {
			Double prev = lastClose.get(e.getKey() - 1);
			if (prev != null) r.put(e.getKey(), (e.getValue() / prev - 1) * 100);
		}
		return r;
	}

	// ───────────────────────── 고점 대비 하락률 (MDD) ─────────────────────────

	private static class Drawdown {
		Map<String, Double> byDate = new HashMap<>(); // 날짜별 사상 최고가 대비 하락률(%)
		double current, ath, mdd1y;
		String athDate = "", mddPeakDate = "", mddTroughDate = "";
		String since = ""; // 빈도 계산에 쓴 데이터 시작일
		List<Map<String, Object>> frequency = new ArrayList<>();

		Map<String, Object> summary() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("current", current);
			m.put("ath", ath);
			m.put("athDate", athDate);
			m.put("mdd1y", mdd1y);
			m.put("mddPeakDate", mddPeakDate);
			m.put("mddTroughDate", mddTroughDate);
			m.put("since", since);
			m.put("frequency", frequency);
			return m;
		}
	}

	private static Drawdown drawdownOf(Daily d) {
		Drawdown r = new Drawdown();
		int n = d.dates.size();

		// 전체 기간의 최고가 기준
		for (int i = 0; i < n; i++) {
			double close = d.closes.get(i);
			if (close > r.ath) { r.ath = close; r.athDate = d.dates.get(i); }
			r.byDate.put(d.dates.get(i), (close / r.ath - 1) * 100);
		}
		r.current = r.byDate.get(d.dates.get(n - 1));
		r.frequency = frequencyOf(d);
		r.since = d.dates.get(0);

		// 최근 1년(252거래일) 안에서의 최대 낙폭: 기간 내 고점 기준
		double peak = 0;
		String peakDate = "";
		for (int i = Math.max(0, n - 252); i < n; i++) {
			double close = d.closes.get(i);
			if (close > peak) { peak = close; peakDate = d.dates.get(i); }
			double dd = (close / peak - 1) * 100;
			if (dd < r.mdd1y) { r.mdd1y = dd; r.mddPeakDate = peakDate; r.mddTroughDate = d.dates.get(i); }
		}
		return r;
	}

	private static final int CRASH_YEARS = 30;          // '지난 급락' 에 보여줄 기간
	private static final double CRASH_THRESHOLD = 15;   // 고점 대비 이만큼(%) 넘게 빠진 구간만 (15% 이하는 뺀다)

	/**
	 * 급락 구간 목록 (최근 것부터): 사상 최고가에서 떨어지기 시작해 다시 최고가를 넘을 때까지가 한 구간.
	 * 가장 깊었던 하락이 CRASH_THRESHOLD 이상이고, 최근 years 년 안에 시작한 구간만.
	 * peak 고점일 · trough 바닥일 · end 회복일(아직이면 null) · last 마지막 거래일 · depth 최대 하락률(%)
	 */
	private static List<Map<String, Object>> crashesOf(Daily d, Drawdown dd, int years) {
		String since = LocalDate.parse(d.dates.get(d.dates.size() - 1)).minusYears(years).toString();
		List<Map<String, Object>> list = new ArrayList<>();
		String peak = d.dates.get(0);
		Map<String, Object> ep = null;
		for (String date : d.dates) {
			double v = dd.byDate.get(date);
			if (v >= -1e-9) {
				if (ep != null) {
					ep.put("end", date);
					if (isCrash(ep, since)) list.add(ep);
					ep = null;
				}
				peak = date;
				continue;
			}
			if (ep == null) {
				ep = new LinkedHashMap<>();
				ep.put("peak", peak);
				ep.put("trough", date);
				ep.put("end", null);
				ep.put("depth", 0.0);
			}
			if (v < (double) ep.get("depth")) { ep.put("depth", v); ep.put("trough", date); }
			ep.put("last", date);
		}
		if (ep != null && isCrash(ep, since)) list.add(ep); // 아직 회복 못 한 구간
		Collections.reverse(list);
		return list;
	}

	private static boolean isCrash(Map<String, Object> ep, String since) {
		return -(double) ep.get("depth") > CRASH_THRESHOLD && ((String) ep.get("peak")).compareTo(since) >= 0;
	}

	private static final int[] FREQUENCY_THRESHOLDS = {5, 10, 20, 30};

	/**
	 * 하락 폭별 빈도: 전체 기간에서 고점 대비 -5% / -10% / -20% / -30% 이상 빠진 적이 몇 번인지, 평균 몇 년에 한 번인지.
	 * 사상 최고가를 새로 쓸 때마다 한 번의 하락 구간이 끝난 것으로 보고, 구간마다 가장 깊었던 하락으로 센다 (진행 중인 구간 포함).
	 */
	private static List<Map<String, Object>> frequencyOf(Daily d) {
		List<Double> episodeLows = new ArrayList<>();
		double peak = 0, low = 0;
		for (double close : d.closes) {
			if (close > peak) {
				if (low < 0) episodeLows.add(low);
				peak = close;
				low = 0;
			} else {
				low = Math.min(low, (close / peak - 1) * 100);
			}
		}
		if (low < 0) episodeLows.add(low);

		LocalDate first = LocalDate.parse(d.dates.get(0));
		LocalDate last = LocalDate.parse(d.dates.get(d.dates.size() - 1));
		double years = ChronoUnit.DAYS.between(first, last) / 365.25;

		List<Map<String, Object>> list = new ArrayList<>();
		for (int t : FREQUENCY_THRESHOLDS) {
			int count = 0;
			for (double l : episodeLows) if (l <= -t) count++;
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("threshold", t);
			m.put("count", count);
			m.put("everyYears", count == 0 ? null : years / count);
			list.add(m);
		}
		return list;
	}

	private static Map<String, Double> byDate(Daily d) {
		Map<String, Double> m = new HashMap<>();
		for (int i = 0; i < d.dates.size(); i++) m.put(d.dates.get(i), d.closes.get(i));
		return m;
	}

	// ───────────────────────── VIX 현재값 ─────────────────────────

	/**
	 * VIX 현재값 · 전일 대비 · 상태 (STABLE 안정 / NERVOUS 주의 / DANGER 위험 / PANIC 패닉).
	 * 실패하면 status 가 ERROR 인 기본값을 돌려준다.
	 */
	public Map<String, Object> getVixIndex() {
		try {
			// 5분 캐시. 가져온 뒤 미국 장이 열렸거나 닫혔으면 5분이 안 지났어도 새로 받는다.
			// 못 받으면 마지막 성공값, 그것도 없으면 ERROR 기본값
			return loadGuarded("cache:vix_index", hit -> !staleSinceMarketEdge(hit.get("fetchedAt")), this::fetchVix, r -> 300);
		} catch (Exception e) {
			log.warn("[market] VIX: {}", e.getMessage());
			Map<String, Object> result = new LinkedHashMap<>();
			result.put("price", "0.00");
			result.put("change", "0.00");
			result.put("percent", "0.00%");
			result.put("isUp", false);
			result.put("status", "ERROR");
			return result;
		}
	}

	private Map<String, Object> fetchVix() throws Exception {
		Map<String, Object> result = new LinkedHashMap<>();
		{
			// 야후 파이낸스 VIX 데이터 요청
			Map<String, String> headers = new HashMap<>();
			headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
			JsonNode meta = getJson("https://query1.finance.yahoo.com/v8/finance/chart/%5EVIX?interval=1d", headers, 5000)
					.path("chart").path("result").path(0).path("meta");
			if (!meta.path("regularMarketPrice").isNumber()) throw new Exception("VIX 응답 형식이 바뀜");

			// 3. 현재값 · 전일 종가
			double cur = meta.get("regularMarketPrice").asDouble();
			double pre = meta.path("previousClose").isNumber() ? meta.get("previousClose").asDouble()
					: meta.path("chartPreviousClose").isNumber() ? meta.get("chartPreviousClose").asDouble() : cur;
			double diff = cur - pre;

			// 4. VIX 상태 단어 정의 (단순화)
			String status;
			if (cur <= 20) {
				status = "STABLE";    // 안정
			} else if (cur <= 30) {
				status = "NERVOUS";   // 주의
			} else if (cur <= 40) {
				status = "DANGER";    // 위험
			} else {
				status = "PANIC";     // 패닉
			}

			// 5. 결과 데이터 구성
			result.put("price", String.format("%.2f", cur));
			result.put("change", String.format("%.2f", Math.abs(diff)));
			result.put("percent", String.format("%.2f%%", pre == 0 ? 0 : Math.abs((diff / pre) * 100)));
			result.put("isUp", diff >= 0);
			result.put("status", status); // STABLE, NERVOUS, DANGER, PANIC
			result.put("fetchedAt", Instant.now().toString()); // 캐시 신선도 확인용
		}
		return result;
	}

	// ───────────────────────── Yahoo Finance ─────────────────────────

	private static class Daily {
		List<String> dates = new ArrayList<>();
		List<Double> closes = new ArrayList<>();
		double price;
		String priceDate;
		Double prevClose;

		Map<String, Object> summary() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("value", price);
			m.put("date", priceDate);
			m.put("changePct", prevClose == null || prevClose == 0 ? null : (price / prevClose - 1) * 100);
			return m;
		}
	}

	private Daily fetchDaily(String symbol) throws Exception {
		return fetchDaily(symbol, false);
	}

	// 일봉은 종목마다 1.5MB 쯤이라, 시장 심리 · 수익률이 같은 지수(^GSPC · ^IXIC)를 연달아 받지 않게 1분 동안 메모리에 둔다.
	// 그 사이 미국 장이 열리거나 닫혔으면 쓰지 않는다 (장 시작 직후 1분마다 다시 받는 흐름을 막지 않게 짧게)
	private static final long DAILY_MEMO_MILLIS = 60 * 1000;
	private final java.util.concurrent.ConcurrentHashMap<String, Object[]> dailyMemo = new java.util.concurrent.ConcurrentHashMap<>();

	/** adjusted: true 면 배당 · 분할을 반영한 수정 종가(adjclose). ETF 를 배당 재투자 수익률로 볼 때 쓴다 */
	private Daily fetchDaily(String symbol, boolean adjusted) throws Exception {
		String memoKey = symbol + (adjusted ? ":adj" : "");
		Object[] memo = dailyMemo.get(memoKey); // { 받은 시각, Daily }
		if (memo != null && System.currentTimeMillis() - (long) memo[0] < DAILY_MEMO_MILLIS
				&& !staleSinceMarketEdge(Instant.ofEpochMilli((long) memo[0]).toString())) return (Daily) memo[1];
		Daily d = fetchDailyIncremental(symbol, adjusted);
		dailyMemo.put(memoKey, new Object[]{ System.currentTimeMillis(), d });
		return d;
	}

	// ── 일봉 기록을 Redis 에 두고 최근 것만 받아 이어 붙이기 ──
	// 전체 기록(period1=0)은 종목마다 1.5MB 쯤이라 10분마다 받으면 야후에 가장 크게 티가 난다.
	// 그래서 전체는 하루에 한 번만 받아 Redis 에 두고, 그 사이에는 최근 한 달 일봉(몇 KB)만 받아 겹치는 날부터 바꿔 끼운다.
	// 하루에 한 번 전체를 다시 받으니 야후가 지난 값을 고쳐도 하루 안에 반영된다
	private static final String DAILY_STORE_KEY = "cache:yahoo_daily:v1:";
	private static final long DAILY_FULL_MILLIS = 24 * 60 * 60 * 1000L; // 전체 기록을 다시 받는 간격
	private static final long DAILY_STORE_SECONDS = 3 * 24 * 60 * 60;   // Redis 보관 (전체 받기가 며칠 실패해도 이어 붙이기는 계속)
	private static final String YAHOO_RECENT_URL = "https://query1.finance.yahoo.com/v8/finance/chart/%s?range=1mo&interval=1d";

	// Redis 에 넣는 모양 (Jackson 이 쓰므로 public)
	public static class StoredDaily {
		public long fullAt;            // 전체 기록을 마지막으로 받은 시각 (ms)
		public List<String> dates;
		public List<Double> closes;
	}

	/**
	 * adjusted(수정 종가)도 이어 붙인다. 수정 종가는 배당 · 분할이 나면 그 전 값 전체가 같은 비율로 다시 계산되므로,
	 * 이어 붙이는 첫날(from)의 새 값 / 받아 둔 값 비율을 그 전 기록 전체에 곱해 맞춘다
	 * (from 이 받아 둔 기록에 없으면 비율을 못 구하니 전체를 다시 받는다)
	 */
	private Daily fetchDailyIncremental(String symbol, boolean adjusted) throws Exception {
		String key = DAILY_STORE_KEY + symbol + (adjusted ? ":adj" : "");
		StoredDaily stored = null;
		try {
			String c = commonUtil.getCache(key);
			if (c != null) stored = mapper.readValue(c, StoredDaily.class);
		} catch (Exception e) {
			stored = null; // 깨졌으면 전체를 새로 받는다
		}
		long now = System.currentTimeMillis();
		boolean needFull = stored == null || stored.dates == null || stored.dates.isEmpty() || now - stored.fullAt > DAILY_FULL_MILLIS;
		if (needFull) {
			try {
				Daily full = fetchDailyFromYahoo(YAHOO_URL, symbol, adjusted);
				storeDaily(key, full, now);
				return full;
			} catch (Exception e) {
				if (stored == null || stored.dates == null || stored.dates.isEmpty()) throw e;
				log.warn("[market] {} 전체 일봉을 못 받아 최근 것만 이어 붙임: {}", symbol, e.getMessage());
			}
		}
		Daily recent = fetchDailyFromYahoo(YAHOO_RECENT_URL, symbol, adjusted);
		String from = recent.dates.get(0);
		// 받아 둔 기록과 최근 한 달이 겹치지 않으면(오래 못 받았음) 이어 붙이면 구멍이 생기니 전체를 받는다
		if (from.compareTo(stored.dates.get(stored.dates.size() - 1)) > 0) {
			Daily full = fetchDailyFromYahoo(YAHOO_URL, symbol, adjusted);
			storeDaily(key, full, now);
			return full;
		}
		double scale = 1;
		if (adjusted) {
			int at = stored.dates.indexOf(from);
			Double old = at < 0 ? null : stored.closes.get(at);
			if (old == null || old == 0) {
				Daily full = fetchDailyFromYahoo(YAHOO_URL, symbol, true);
				storeDaily(key, full, now);
				return full;
			}
			scale = recent.closes.get(0) / old;
		}
		Daily merged = new Daily();
		for (int i = 0; i < stored.dates.size() && stored.dates.get(i).compareTo(from) < 0; i++) {
			merged.dates.add(stored.dates.get(i));
			merged.closes.add(stored.closes.get(i) * scale);
		}
		merged.dates.addAll(recent.dates);
		merged.closes.addAll(recent.closes);
		merged.price = recent.price;
		merged.priceDate = recent.priceDate;
		merged.prevClose = recent.prevClose;
		storeDaily(key, merged, stored.fullAt);
		return merged;
	}

	private void storeDaily(String key, Daily d, long fullAt) {
		try {
			StoredDaily s = new StoredDaily();
			s.fullAt = fullAt;
			s.dates = d.dates;
			s.closes = d.closes;
			commonUtil.setCache(key, mapper.writeValueAsString(s), DAILY_STORE_SECONDS);
		} catch (Exception e) {
			log.warn("[market] 일봉 저장 실패 {}: {}", key, e.getMessage());
		}
	}

	private Daily fetchDailyFromYahoo(String urlFormat, String symbol, boolean adjusted) throws Exception {
		Map<String, String> headers = new HashMap<>();
		headers.put("User-Agent", "Mozilla/5.0");
		JsonNode r = getJson(String.format(urlFormat, symbol.replace("^", "%5E")), headers, 8000)
				.path("chart").path("result").path(0);
		if (r.isMissingNode()) throw new Exception(symbol + " 데이터 없음");

		JsonNode timestamps = r.path("timestamp");
		JsonNode closes = adjusted
				? r.path("indicators").path("adjclose").path(0).path("adjclose")
				: r.path("indicators").path("quote").path(0).path("close");
		Daily d = new Daily();
		for (int i = 0; i < timestamps.size(); i++) {
			if (closes.path(i).isNull() || closes.path(i).isMissingNode()) continue;
			d.dates.add(toDate(timestamps.get(i).asLong() * 1000));
			d.closes.add(closes.get(i).asDouble());
		}
		if (d.dates.isEmpty()) throw new Exception(symbol + " 데이터 없음");

		// 현재가는 장중 값일 수 있으므로, 등락률은 그 시각 이전 마지막 일봉 종가와 비교한다
		JsonNode meta = r.path("meta");
		int last = d.dates.size() - 1;
		d.price = meta.has("regularMarketPrice") ? meta.get("regularMarketPrice").asDouble() : d.closes.get(last);
		d.priceDate = meta.has("regularMarketTime") ? toDate(meta.get("regularMarketTime").asLong() * 1000) : d.dates.get(last);
		for (int i = last; i >= 0; i--) {
			if (d.dates.get(i).compareTo(d.priceDate) < 0) { d.prevClose = d.closes.get(i); break; }
		}
		return d;
	}

	// ───────────────────────── CNN 공포탐욕지수 ─────────────────────────

	// Redis 백업용으로 Jackson 직렬화하므로 필드는 public
	public static class FearGreed {
		public int score;
		public String rating;
		public Integer prevScore;
		public Map<String, Integer> byDate = new HashMap<>();

		Map<String, Object> summary() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("score", score);
			m.put("rating", rating);
			m.put("prevScore", prevScore);
			m.put("diff", prevScore == null ? null : score - prevScore);
			return m;
		}
	}

	// CNN 이 막히면 마지막으로 받아둔 값을 쓰고, 그것도 없으면 null (공포탐욕지수 카드만 비운다)
	// CNN 은 가장 잘 막히는 곳이라 따로 아껴 부른다: 성공하면 3시간 캐시, 실패하면 1시간 동안 다시 안 부르고 마지막 값 (7일 보관)
	private static final String FEAR_GREED_CACHE_KEY = "cache:fear_greed:v1";
	private static final String FEAR_GREED_FAIL_KEY = "cache:fear_greed:fail:v2"; // 키를 바꿔 배포 즉시 다시 시도
	private static final long FEAR_GREED_SECONDS = 3 * 60 * 60;     // 점수는 하루에 몇 번 안 바뀌고 그래프는 날마다 한 점
	private static final long FEAR_GREED_FAIL_SECONDS = 60 * 60;    // 막혔을 때 금방 다시 두드리면 더 오래 막힌다

	private FearGreed getFearGreed() {
		try {
			String cached = commonUtil.getCache(FEAR_GREED_CACHE_KEY);
			if (cached != null) return mapper.readValue(cached, FearGreed.class);
		} catch (Exception ignore) {
			// 캐시가 깨졌으면 새로 받는다
		}
		try {
			if (commonUtil.getCache(FEAR_GREED_FAIL_KEY) != null) throw new Exception("최근에 실패해서 쉬는 중");
			FearGreed fg = fetchCnnFearGreed();
			String json = mapper.writeValueAsString(fg);
			commonUtil.setCache(FEAR_GREED_CACHE_KEY, json, FEAR_GREED_SECONDS);
			commonUtil.setCache(FEAR_GREED_BACKUP_KEY, json, BACKUP_SECONDS);
			return fg;
		} catch (Exception e) {
			log.warn("[market] 공포탐욕지수: {}", e.getMessage());
			if (!String.valueOf(e.getMessage()).startsWith("최근에")) commonUtil.setCache(FEAR_GREED_FAIL_KEY, "1", FEAR_GREED_FAIL_SECONDS);
			try {
				String backup = commonUtil.getCache(FEAR_GREED_BACKUP_KEY);
				return backup == null ? null : mapper.readValue(backup, FearGreed.class);
			} catch (Exception ignore) {
				return null;
			}
		}
	}

	private FearGreed fetchCnnFearGreed() throws Exception {
		Map<String, String> headers = new HashMap<>();
		// cnn.com 페이지에서 브라우저가 보내는 요청과 최대한 같게 (cross-site fetch)
		headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
		headers.put("Accept", "application/json, text/plain, */*");
		headers.put("Accept-Language", "en-US,en;q=0.9,ko;q=0.8");
		headers.put("Referer", "https://www.cnn.com/");
		headers.put("Origin", "https://www.cnn.com");
		headers.put("Sec-Fetch-Site", "cross-site");
		headers.put("Sec-Fetch-Mode", "cors");
		headers.put("Sec-Fetch-Dest", "empty");
		// 앞에서부터 차례로 시도: 전체 기록(2020-01-01 부터) → 1년 전부터 → 시작일 없이(최근 1년).
		// 2026-12 에 전체 기록 요청이 HTTP 500 을 주기 시작해서, 하나가 막혀도 다음 것으로 받는다
		String[] urls = {
				CNN_URL + "/2020-01-01",
				CNN_URL + "/" + java.time.LocalDate.now(ZoneOffset.UTC).minusYears(1),
				CNN_URL,
		};
		JsonNode json = null;
		Exception last = null;
		for (String url : urls) {
			try {
				json = getJson(url, headers, 8000);
				if (json.path("fear_and_greed").path("score").isNumber()) break;
				last = new Exception("CNN 응답 형식이 바뀜 (" + url + ")");
			} catch (Exception e) {
				last = e;
				log.warn("[market] 공포탐욕지수 {} 실패: {}", url, e.getMessage());
			}
			json = null;
		}
		if (json == null) throw last;

		JsonNode fng = json.path("fear_and_greed");
		if (!fng.path("score").isNumber()) throw new Exception("CNN 응답 형식이 바뀜");

		FearGreed fg = new FearGreed();
		fg.score = (int) Math.round(fng.get("score").asDouble());
		fg.rating = fng.path("rating").asText();
		if (fng.path("previous_close").isNumber()) fg.prevScore = (int) Math.round(fng.get("previous_close").asDouble());
		for (JsonNode point : json.path("fear_and_greed_historical").path("data")) {
			fg.byDate.put(toDate(point.path("x").asLong()), (int) Math.round(point.path("y").asDouble()));
		}
		// 최근 1년치만 받은 경우에도 그래프 기록이 줄지 않게, 전에 받아 둔 날짜를 더한다 (새로 받은 값이 우선)
		try {
			String backup = commonUtil.getCache(FEAR_GREED_BACKUP_KEY);
			if (backup != null) mapper.readValue(backup, FearGreed.class).byDate.forEach(fg.byDate::putIfAbsent);
		} catch (Exception ignore) {
			// 백업이 깨졌으면 받은 것만
		}
		return fg;
	}

	// ───────────────────────── 오늘 하루 (1일 차트): S&P 500 · 나스닥 ─────────────────────────

	private static final String INTRADAY_CACHE_KEY = "cache:market_intraday:v3";
	private static final String INTRADAY_URL = "https://query1.finance.yahoo.com/v8/finance/chart/%s?range=5d&interval=5m";
	private static final int SESSION_MINUTES = 390; // 미국 정규장 9:30~16:00 (6시간 30분)

	// { 키, 이름, 야후 심볼, 거래소 시간대, 장 시작, 선물 심볼, 선물 이름 }
	private static final String[][] INTRADAY_INDEXES = {
			{ "snp", "S&P 500", "^GSPC", "America/New_York", "09:30", "ES=F", "S&P 500" },
			{ "nasdaq", "나스닥", "^IXIC", "America/New_York", "09:30", "NQ=F", "나스닥" },
	};
	// 선물: 5일치 5분봉에서 x축 구간(뉴욕 20:00 ~ 다음 날 9:30)과 그 앞 정규장 종가 자리만 쓴다
	private static final String FUTURES_URL = "https://query1.finance.yahoo.com/v8/finance/chart/%s?range=5d&interval=5m";
	private static final long FUTURES_LIVE_SECONDS = 30 * 60; // 야후 선물은 10분쯤 늦다. 마지막 체결이 이보다 오래되면 쉬는 중(휴일 등)

	// 미국 장 구간 (뉴욕 시각). 한국 시각은 서머타임에 따라 한 시간씩 옮겨 간다
	private static final LocalTime DAY_START = LocalTime.of(20, 0);   // 데이마켓 20:00 ~ 4:00
	private static final LocalTime PRE_START = LocalTime.of(4, 0);    // 프리마켓 4:00 ~ 9:30
	private static final LocalTime REG_START = LocalTime.of(9, 30);   // 정규장 9:30 ~ 16:00
	private static final LocalTime AFTER_START = LocalTime.of(16, 0); // 애프터마켓 16:00 ~ 20:00
	private static final String DAY = "데이마켓", PRE = "프리마켓", REGULAR = "정규장", AFTER = "애프터마켓", HOLIDAY = "휴장(공휴일)";

	/**
	 * S&P 500 · 나스닥 1일 차트. points: [x축 시작(open)부터 지난 분, %]. source: index | futures. x축은 화면에서 한국 시각으로 그린다:
	 * - 데이마켓 · 프리마켓: 데이마켓 시작(뉴욕 20:00) ~ 프리마켓 끝(다음 날 9:30). 선물(ES=F · NQ=F), 바로 앞 정규장 마감(16:00) 대비 %
	 * - 정규장 · 애프터마켓 · 주말 · 휴일: 정규장 시작(9:30) ~ 끝(16:00). 지수 마지막 거래일, 전일 종가 대비 %
	 * 지금 움직이는 게 있으면 1분, 없으면 10분 캐시. 구간이 바뀌는 시각을 넘겨 캐시하지 않는다
	 */
	public Map<String, Object> getIntraday() throws Exception {
		return loadGuarded(INTRADAY_CACHE_KEY, hit -> true, this::buildIntraday, MarketService::intradayTtl);
	}

	private static long intradayTtl(Map<String, Object> result) {
		long ttl = Boolean.TRUE.equals(result.get("live")) ? 60 : CACHE_SECONDS;
		// 정규장이 열린 지 30분 안인데 야후가 아직 오늘 봉을 안 줬으면(휴장처럼 보임) 1분 뒤 다시
		if (HOLIDAY.equals(result.get("session")) && sessionDateIfOpen().isPresent() && minutesSinceOpen() < 30) ttl = STALE_RETRY_SECONDS;
		return Math.max(5, Math.min(ttl, secondsToNextEdge(ZonedDateTime.now(NEW_YORK)) + 2));
	}

	// 다음 구간 경계(뉴욕 4:00 · 9:30 · 16:00 · 20:00)까지 초
	static long secondsToNextEdge(ZonedDateTime ny) {
		long best = Long.MAX_VALUE;
		for (int d = 0; d <= 1; d++) {
			for (LocalTime t : new LocalTime[]{ PRE_START, REG_START, AFTER_START, DAY_START }) {
				ZonedDateTime edge = ZonedDateTime.of(ny.toLocalDate().plusDays(d), t, NEW_YORK);
				if (edge.isAfter(ny)) best = Math.min(best, ChronoUnit.SECONDS.between(ny, edge));
			}
		}
		return best;
	}

	/**
	 * 시계로 본 지금 구간 (뉴욕 시각). 데이마켓은 일 20:00 에 처음 열리고(한국 월요일 낮) 금 4:00 에 마지막으로 닫힌다.
	 * 금 20:00 ~ 일 20:00 은 주말 휴장 (재개 = 일 20:00 뉴욕 = 한국 월 10:00, 서머타임이면 09:00)
	 */
	static String sessionAt(ZonedDateTime ny) {
		DayOfWeek dow = ny.getDayOfWeek();
		LocalTime t = ny.toLocalTime();
		boolean weekend = dow == DayOfWeek.SATURDAY
				|| (dow == DayOfWeek.SUNDAY && t.isBefore(DAY_START))
				|| (dow == DayOfWeek.FRIDAY && !t.isBefore(DAY_START));
		if (weekend) {
			ZonedDateTime reopen = ny.toLocalDate().with(java.time.temporal.TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
					.atTime(DAY_START).atZone(NEW_YORK).withZoneSameInstant(ZoneId.of("Asia/Seoul"));
			return String.format("주말 휴장 (한국시간 %02d:%02d 재개)", reopen.getHour(), reopen.getMinute());
		}
		if (!t.isBefore(DAY_START) || t.isBefore(PRE_START)) return DAY;
		if (t.isBefore(REG_START)) return PRE;
		if (t.isBefore(AFTER_START)) return REGULAR;
		return AFTER;
	}

	private Map<String, Object> buildIntraday() throws Exception {
		ZonedDateTime ny = ZonedDateTime.now(NEW_YORK);
		String session = sessionAt(ny);
		if (DAY.equals(session) || PRE.equals(session)) {
			// 4:00 전(데이마켓 뒤쪽 · 프리마켓)이면 어제 20:00 부터, 20:00 뒤면 오늘 20:00 부터
			LocalDate startDay = ny.toLocalTime().isBefore(DAY_START) ? ny.toLocalDate().minusDays(1) : ny.toLocalDate();
			Instant start = ZonedDateTime.of(startDay, DAY_START, NEW_YORK).toInstant();
			Instant end = ZonedDateTime.of(startDay.plusDays(1), REG_START, NEW_YORK).toInstant();
			Instant base = ZonedDateTime.of(startDay, AFTER_START, NEW_YORK).toInstant(); // 바로 앞 정규장 마감
			try {
				List<Map<String, Object>> futures = new ArrayList<>();
				boolean live = false;
				for (String[] ix : INTRADAY_INDEXES) {
					Map<String, Object> m = fetchFutures(ix, start, end, base);
					futures.add(m);
					live |= Boolean.TRUE.equals(m.get("live"));
				}
				return intradayResult(futures, live, "futures", live ? session : HOLIDAY); // 선물도 멈췄으면 미국 휴일
			} catch (Exception e) {
				log.warn("[market] 선물 1일 데이터를 못 받아 지수 마지막 거래일로 보여줌: {}", e.getMessage());
			}
		}
		List<Map<String, Object>> indexes = new ArrayList<>();
		boolean live = false;
		for (String[] ix : INTRADAY_INDEXES) {
			Map<String, Object> m = fetchIntraday(ix);
			indexes.add(m);
			live |= Boolean.TRUE.equals(m.get("live"));
		}
		// 평일 정규장 · 애프터마켓 시간인데 오늘 지수가 없으면 미국 휴일
		if ((REGULAR.equals(session) || AFTER.equals(session)) && !ny.toLocalDate().toString().equals(indexes.get(0).get("date"))) {
			session = HOLIDAY;
		}
		return intradayResult(indexes, live, "index", session);
	}

	private static Map<String, Object> intradayResult(List<Map<String, Object>> indexes, boolean live, String source, String session) {
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("indexes", indexes);
		result.put("live", live);
		result.put("source", source);
		result.put("session", session);
		result.put("updatedAt", Instant.now().toString());
		return result;
	}

	private Map<String, Object> fetchIntraday(String[] ix) throws Exception {
		Map<String, String> headers = new HashMap<>();
		headers.put("User-Agent", "Mozilla/5.0");
		JsonNode r = getJson(String.format(INTRADAY_URL, ix[2].replace("^", "%5E")), headers, 8000)
				.path("chart").path("result").path(0);
		JsonNode ts = r.path("timestamp");
		JsonNode closes = r.path("indicators").path("quote").path(0).path("close");
		if (ts.size() == 0) throw new Exception(ix[2] + " 1일 데이터 없음");
		ZoneId zone = ZoneId.of(ix[3]);
		JsonNode meta = r.path("meta");

		// 마지막 거래일만 (5일치 중 가장 늦은 날짜)
		LocalDate day = Instant.ofEpochSecond(ts.get(ts.size() - 1).asLong()).atZone(zone).toLocalDate();
		Instant open = ZonedDateTime.of(day, LocalTime.parse(ix[4]), zone).toInstant();
		Instant close = open.plus(SESSION_MINUTES, ChronoUnit.MINUTES);
		List<long[]> times = new ArrayList<>();   // 장 시작부터 지난 분
		List<Double> values = new ArrayList<>();
		Double prevDayLast = null;                // 전날 마지막 봉 (전일 종가가 없을 때만 쓴다)
		for (int i = 0; i < ts.size(); i++) {
			if (closes.path(i).isNull() || closes.path(i).isMissingNode()) continue;
			Instant t = Instant.ofEpochSecond(ts.get(i).asLong());
			if (t.atZone(zone).toLocalDate().isBefore(day)) { prevDayLast = closes.get(i).asDouble(); continue; }
			times.add(new long[]{ ChronoUnit.MINUTES.between(open, t) });
			values.add(closes.get(i).asDouble());
		}

		// 현재가(장중) 또는 종가(마감): 마지막 봉보다 늦으면 그 시각에 한 점 더 (5분봉에 종가가 빠지는 경우)
		double price = values.get(values.size() - 1);
		if (meta.path("regularMarketPrice").isNumber() && meta.path("regularMarketTime").isNumber()) {
			Instant pt = Instant.ofEpochSecond(meta.get("regularMarketTime").asLong());
			if (!pt.atZone(zone).toLocalDate().isBefore(day)) {
				price = meta.get("regularMarketPrice").asDouble();
				long minute = Math.min(SESSION_MINUTES, ChronoUnit.MINUTES.between(open, pt));
				if (minute > times.get(times.size() - 1)[0]) { times.add(new long[]{ minute }); values.add(price); }
			}
		}
		Double prev = meta.path("previousClose").isNumber() ? Double.valueOf(meta.get("previousClose").asDouble()) : prevDayLast;
		if (prev == null || prev == 0) throw new Exception(ix[2] + " 전일 종가 없음");

		List<Object[]> points = new ArrayList<>();
		for (int i = 0; i < times.size(); i++) {
			long minute = Math.max(0, Math.min(SESSION_MINUTES, times.get(i)[0]));
			points.add(new Object[]{ minute, Math.round((values.get(i) / prev - 1) * 10000) / 100.0 });
		}
		Instant now = Instant.now();
		boolean live = day.equals(now.atZone(zone).toLocalDate()) && !now.isBefore(open) && now.isBefore(close.plus(10, ChronoUnit.MINUTES));

		Map<String, Object> m = new LinkedHashMap<>();
		m.put("key", ix[0]);
		m.put("name", ix[1]);
		m.put("source", "index");
		m.put("symbol", ix[2]);
		m.put("date", day.toString());                 // 거래소 날짜
		m.put("open", open.getEpochSecond());           // 장 시작 (초)
		m.put("minutes", SESSION_MINUTES);
		m.put("live", live);
		m.put("prevClose", prev);
		m.put("price", price);
		m.put("changePct", Math.round((price / prev - 1) * 10000) / 100.0);
		m.put("asOf", Instant.ofEpochSecond(meta.path("regularMarketTime").asLong(ts.get(ts.size() - 1).asLong())).toString());
		m.put("points", points);
		return m;
	}

	/**
	 * 선물 5분봉 중 start ~ end 를 base(바로 앞 정규장 마감) 직전 값 대비 % 로. 형식은 fetchIntraday 와 같다 (open = start).
	 * 0분 자리에는 start 직전 값을 둬서 선이 x축 시작부터 그려진다
	 */
	private Map<String, Object> fetchFutures(String[] ix, Instant start, Instant end, Instant base) throws Exception {
		Map<String, String> headers = new HashMap<>();
		headers.put("User-Agent", "Mozilla/5.0");
		JsonNode r = getJson(String.format(FUTURES_URL, ix[5].replace("=", "%3D")), headers, 8000)
				.path("chart").path("result").path(0);
		JsonNode ts = r.path("timestamp");
		JsonNode closes = r.path("indicators").path("quote").path(0).path("close");
		JsonNode meta = r.path("meta");
		if (ts.size() == 0) throw new Exception(ix[5] + " 1일 데이터 없음");

		long s = start.getEpochSecond();
		long e = end.getEpochSecond();
		long b = base.getEpochSecond();
		int minutes = (int) ((e - s) / 60);
		Double prev = null;   // 정규장 마감 직전 값 (기준)
		Double before = null; // x축 시작 직전 값
		List<Object[]> raw = new ArrayList<>(); // [분, 값]
		for (int i = 0; i < ts.size(); i++) {
			if (closes.path(i).isNull() || closes.path(i).isMissingNode()) continue;
			long t = ts.get(i).asLong();
			double v = closes.get(i).asDouble();
			if (t < b) prev = v;
			if (t < s) { before = v; continue; }
			if (t > e) continue;
			raw.add(new Object[]{ (t - s) / 60, v });
		}
		// 마지막 봉보다 늦은 현재가가 있으면 한 점 더
		long priceTime = meta.path("regularMarketTime").asLong(0);
		if (meta.path("regularMarketPrice").isNumber() && priceTime >= s && priceTime <= e) {
			double p = meta.get("regularMarketPrice").asDouble();
			long minute = (priceTime - s) / 60;
			if (raw.isEmpty() || minute > (long) raw.get(raw.size() - 1)[0]) raw.add(new Object[]{ minute, p });
			else raw.get(raw.size() - 1)[1] = p;
		}
		if (before != null && (raw.isEmpty() || (long) raw.get(0)[0] > 0)) raw.add(0, new Object[]{ 0L, before });
		if (raw.isEmpty()) throw new Exception(ix[5] + " 1일 데이터 없음");
		if (prev == null || prev == 0) throw new Exception(ix[5] + " 정규장 마감 값 없음");

		List<Object[]> points = new ArrayList<>();
		for (Object[] p : raw) points.add(new Object[]{ p[0], Math.round(((double) p[1] / prev - 1) * 10000) / 100.0 });
		double price = (double) raw.get(raw.size() - 1)[1];
		long now = Instant.now().getEpochSecond();
		boolean live = priceTime > 0 && now - priceTime < FUTURES_LIVE_SECONDS;

		Map<String, Object> m = new LinkedHashMap<>();
		m.put("key", ix[0]);
		m.put("name", ix[6]);
		m.put("source", "futures");
		m.put("symbol", ix[5]);
		m.put("date", start.atZone(ZoneId.of(ix[3])).toLocalDate().toString());
		m.put("open", s);           // x축 시작 (초)
		m.put("minutes", minutes);  // x축 길이 (분)
		m.put("live", live);
		m.put("prevClose", prev);
		m.put("price", price);
		m.put("changePct", Math.round((price / prev - 1) * 10000) / 100.0);
		m.put("asOf", Instant.ofEpochSecond(priceTime > 0 ? priceTime : ts.get(ts.size() - 1).asLong()).toString());
		m.put("points", points);
		return m;
	}

	// ───────────────────────── 공통 ─────────────────────────

	// 사이트별 차단 방지(분당 상한 · 막히면 사이트 전체 쉬기)는 ScrapeGuard 가 Redis 로 지킨다. 다른 서비스와 카운터를 같이 쓴다

	private JsonNode getJson(String address, Map<String, String> headers, int timeoutMs) throws Exception {
		URL url = new URL(address);
		String host = url.getHost();
		scrapeGuard.before(host);
		HttpURLConnection conn = (HttpURLConnection) url.openConnection();
		try {
			conn.setRequestMethod("GET");
			for (Map.Entry<String, String> h : headers.entrySet()) conn.setRequestProperty(h.getKey(), h.getValue());
			conn.setConnectTimeout(timeoutMs);
			conn.setReadTimeout(timeoutMs);
			int code = conn.getResponseCode();
			scrapeGuard.after(host, code);
			if (code != 200) throw new Exception(address.contains("cnn") ? "CNN 차단됨 (HTTP " + code + ")" : "HTTP " + code);
			try (InputStream in = conn.getInputStream()) {
				return mapper.readTree(in);
			}
		} finally {
			conn.disconnect();
		}
	}

	private static String toDate(long epochMillis) {
		return Instant.ofEpochMilli(epochMillis).atOffset(ZoneOffset.UTC).toLocalDate().toString();
	}
}
