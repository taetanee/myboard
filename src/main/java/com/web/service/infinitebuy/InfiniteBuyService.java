package com.web.service.infinitebuy;

import com.web.common.Const;
import com.web.common.MyException;
import com.web.common.util.CommonUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 무한매수법 자동매매
 * 매 거래일 미국 동부 10:05(정규장 개장 35분 후)에 그날 주문을 한 번 낸다.
 * 해외주식 주문은 당일 유효라 매일 새로 낸다.
 */
@Slf4j
@Service
public class InfiniteBuyService {

	public static final String TRIGGER_SCHEDULE = "SCHEDULE";
	public static final String TRIGGER_MANUAL   = "MANUAL";

	private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
	private static final ZoneId SEOUL    = ZoneId.of("Asia/Seoul");
	private static final LocalTime RUN_TIME = LocalTime.of(10, 5);
	private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
	private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("yyyyMMdd");

	@Autowired private MongoTemplate mongoTemplate;
	@Autowired private KisApiClient kis;

	@Value("${infinite-buy.admin-key:}")
	private String configuredAdminKey;

	// ─────────────────────────────────────────────
	//  스케줄
	// ─────────────────────────────────────────────
	@Scheduled(cron = "0 5 10 * * MON-FRI", zone = "America/New_York")
	public void scheduledRun() {
		InfiniteBuyConfig cfg = getConfig();
		if (!cfg.isEnabled()) return;
		log.info("[InfiniteBuy] 스케줄 실행 시작 ({}, {})", cfg.getSymbol(), cfg.isDryRun() ? "DRY_RUN" : "LIVE");
		try {
			InfiniteBuyLog result = run(TRIGGER_SCHEDULE);
			log.info("[InfiniteBuy] 스케줄 실행 완료: {} {}", result.getStatus(), CommonUtil.isEmptyOrNull(result.getMessage()) ? "" : result.getMessage());
		} catch (Exception e) {
			log.error("[InfiniteBuy] 스케줄 실행 실패: {}", e.getMessage());
		}
	}

	// ─────────────────────────────────────────────
	//  인증
	// ─────────────────────────────────────────────
	public void requireAdmin(String adminKey) throws MyException {
		if (CommonUtil.isEmptyOrNull(configuredAdminKey) || !configuredAdminKey.equals(adminKey)) {
			throw new MyException(Const.FORBIDDEN_ADMIN_ERROR);
		}
	}

	// ─────────────────────────────────────────────
	//  설정
	// ─────────────────────────────────────────────
	public InfiniteBuyConfig getConfig() {
		InfiniteBuyConfig cfg = mongoTemplate.findById(InfiniteBuyConfig.DEFAULT_ID, InfiniteBuyConfig.class);
		return cfg != null ? cfg : new InfiniteBuyConfig();
	}

	public InfiniteBuyConfig saveConfig(Map<String, Object> param) {
		InfiniteBuyConfig cfg = getConfig();
		if (param.containsKey("enabled"))   cfg.setEnabled(Boolean.TRUE.equals(param.get("enabled")));
		if (param.containsKey("dryRun"))    cfg.setDryRun(!Boolean.FALSE.equals(param.get("dryRun")));
		if (param.containsKey("symbol"))    cfg.setSymbol(requireText(param.get("symbol"), "종목").toUpperCase());
		if (param.containsKey("exchange")) {
			String ex = requireText(param.get("exchange"), "거래소").toUpperCase();
			if (!Arrays.asList("NASD", "NYSE", "AMEX").contains(ex)) throw new IllegalArgumentException("거래소는 NASD / NYSE / AMEX 중 하나여야 합니다.");
			cfg.setExchange(ex);
		}
		if (param.containsKey("principal"))          cfg.setPrincipal(requirePositive(param.get("principal"), "원금"));
		if (param.containsKey("targetPct"))          cfg.setTargetPct(requirePositive(param.get("targetPct"), "목표 수익률"));
		if (param.containsKey("quarterSellPct"))     cfg.setQuarterSellPct(requirePositive(param.get("quarterSellPct"), "1/4 매도 수익률"));
		if (param.containsKey("firstBuyPremiumPct")) cfg.setFirstBuyPremiumPct(requirePositive(param.get("firstBuyPremiumPct"), "첫 매수 큰수"));
		if (param.containsKey("splits")) {
			int splits = requirePositive(param.get("splits"), "분할 수").intValue();
			if (splits < 2 || splits > 100) throw new IllegalArgumentException("분할 수는 2~100 사이여야 합니다.");
			cfg.setSplits(splits);
		}
		if (param.containsKey("exhaustedAction")) {
			String a = String.valueOf(param.get("exhaustedAction"));
			if (!InfiniteBuyConfig.EXHAUSTED_HOLD.equals(a) && !InfiniteBuyConfig.EXHAUSTED_QUARTER_MOC.equals(a)) {
				throw new IllegalArgumentException("소진 시 동작 값이 올바르지 않습니다.");
			}
			cfg.setExhaustedAction(a);
		}
		if (cfg.getQuarterSellPct().compareTo(cfg.getTargetPct()) >= 0) {
			throw new IllegalArgumentException("1/4 매도 수익률은 목표 수익률보다 작아야 합니다.");
		}
		if (cfg.isEnabled() && cfg.getPrincipal().signum() <= 0) {
			throw new IllegalArgumentException("자동매매를 켜려면 원금을 먼저 설정하세요.");
		}
		mongoTemplate.save(cfg);
		log.info("[InfiniteBuy] 설정 변경: enabled={}, dryRun={}, symbol={}, principal={}, splits={}",
				cfg.isEnabled(), cfg.isDryRun(), cfg.getSymbol(), cfg.getPrincipal(), cfg.getSplits());
		return cfg;
	}

	// ─────────────────────────────────────────────
	//  실행
	// ─────────────────────────────────────────────
	public synchronized InfiniteBuyLog run(String trigger) throws Exception {
		InfiniteBuyConfig cfg = getConfig();
		if (cfg.getPrincipal().signum() <= 0) throw new IllegalStateException("원금이 설정되지 않았습니다.");

		boolean live = !cfg.isDryRun();
		String tradeDate = LocalDate.now(NEW_YORK).toString();
		String id = cfg.getSymbol() + "_" + tradeDate + "_" + (live ? "LIVE" : "DRY");

		// 같은 거래일 중복 주문 방지 (전체 실패한 날만 재시도 허용)
		if (live) {
			InfiniteBuyLog prev = mongoTemplate.findById(id, InfiniteBuyLog.class);
			if (prev != null && !InfiniteBuyLog.STATUS_FAILED.equals(prev.getStatus())) {
				throw new IllegalStateException("오늘(" + tradeDate + ") 이미 주문을 냈습니다. 상태: " + prev.getStatus());
			}
		}

		InfiniteBuyLog result = new InfiniteBuyLog();
		result.setId(id);
		result.setSymbol(cfg.getSymbol());
		result.setTradeDate(tradeDate);
		result.setRunAt(LocalDateTime.now(SEOUL).format(DT));
		result.setTrigger(trigger);
		result.setLive(live);

		try {
			Map<String, Object> pos = kis.getPosition(cfg.getExchange(), cfg.getSymbol());
			Map<String, Object> quote = kis.getQuote(cfg.getExchange(), cfg.getSymbol());
			BigDecimal prevClose = (BigDecimal) quote.get("prevClose");
			if (prevClose.signum() <= 0) throw new IllegalStateException("전일 종가를 가져오지 못했습니다.");

			InfiniteBuyStrategy.Plan plan = InfiniteBuyStrategy.plan(cfg,
					(Integer) pos.get("qty"), (Integer) pos.get("sellableQty"), (BigDecimal) pos.get("avgPrice"), prevClose);

			result.setQty((Integer) pos.get("qty"));
			result.setAvgPrice((BigDecimal) pos.get("avgPrice"));
			result.setPrevClose(prevClose);
			result.setLastPrice((BigDecimal) quote.get("last"));
			result.setUnit(plan.getUnit());
			result.setT(plan.getT());
			result.setPhase(plan.getPhase());
			result.setWarnings(plan.getWarnings());

			int ok = 0;
			for (InfiniteBuyStrategy.PlannedOrder po : plan.getOrders()) {
				InfiniteBuyLog.OrderResult r = new InfiniteBuyLog.OrderResult();
				r.setSide(po.getSide());
				r.setType(po.getType());
				r.setQty(po.getQty());
				r.setPrice(po.getPrice());
				r.setLabel(po.getLabel());
				if (live) {
					try {
						r.setOrderNo(kis.placeOrder(cfg.getExchange(), cfg.getSymbol(), po.getSide(), po.getType(), po.getQty(), po.getPrice()));
						r.setSuccess(true);
						ok++;
					} catch (Exception e) {
						r.setMessage(e.getMessage());
						log.error("[InfiniteBuy] 주문 실패 {} {} {}주 @{}: {}", po.getSide(), po.getType(), po.getQty(), po.getPrice(), e.getMessage());
					}
					Thread.sleep(200); // 초당 호출 제한 여유
				}
				result.getOrders().add(r);
			}

			if (!live) {
				result.setStatus(InfiniteBuyLog.STATUS_DRY_RUN);
			} else if (plan.getOrders().isEmpty()) {
				result.setStatus(InfiniteBuyLog.STATUS_ORDERED);
				result.setMessage("낼 주문이 없습니다.");
			} else if (ok == plan.getOrders().size()) {
				result.setStatus(InfiniteBuyLog.STATUS_ORDERED);
			} else if (ok == 0) {
				result.setStatus(InfiniteBuyLog.STATUS_FAILED);
				result.setMessage("모든 주문이 실패했습니다.");
			} else {
				result.setStatus(InfiniteBuyLog.STATUS_PARTIAL);
				result.setMessage("일부 주문이 실패했습니다. MTS에서 확인하세요.");
			}
		} catch (Exception e) {
			result.setStatus(InfiniteBuyLog.STATUS_FAILED);
			result.setMessage(e.getMessage());
		}

		mongoTemplate.save(result);
		return result;
	}

	// ─────────────────────────────────────────────
	//  조회
	// ─────────────────────────────────────────────

	/** 대시보드용 현황. 한투 조회가 실패해도 설정·기록은 돌려준다 */
	public Map<String, Object> getStatus() {
		InfiniteBuyConfig cfg = getConfig();
		Map<String, Object> status = new LinkedHashMap<>();
		status.put("config", cfg);
		status.put("kisConfigured", kis.isConfigured());
		status.put("mock", kis.isMock());
		status.put("account", kis.getMaskedAccount());
		status.put("nextRunAt", nextRunAt().withZoneSameInstant(SEOUL).format(DT));
		status.put("logs", getLogs(60));

		if (!kis.isConfigured()) {
			status.put("kisError", "한국투자증권 API 키가 설정되지 않았습니다.");
			return status;
		}
		try {
			Map<String, Object> pos = kis.getPosition(cfg.getExchange(), cfg.getSymbol());
			Map<String, Object> quote = kis.getQuote(cfg.getExchange(), cfg.getSymbol());
			status.put("position", pos);
			status.put("quote", quote);
			status.put("plan", InfiniteBuyStrategy.plan(cfg,
					(Integer) pos.get("qty"), (Integer) pos.get("sellableQty"),
					(BigDecimal) pos.get("avgPrice"), (BigDecimal) quote.get("prevClose")));
			status.put("buyingPower", kis.getBuyingPower(cfg.getExchange(), cfg.getSymbol(), (BigDecimal) quote.get("last")));
			status.put("unfilled", kis.getUnfilledOrders(cfg.getExchange()));
			LocalDate today = LocalDate.now(SEOUL);
			status.put("executions", kis.getExecutions(cfg.getExchange(), cfg.getSymbol(),
					today.minusDays(60).format(YMD), today.format(YMD)));
		} catch (Exception e) {
			log.warn("[InfiniteBuy] 현황 조회 실패: {}", e.getMessage());
			status.put("kisError", e.getMessage());
		}
		return status;
	}

	public List<InfiniteBuyLog> getLogs(int limit) {
		Query q = new Query().with(Sort.by(Sort.Direction.DESC, "runAt")).limit(limit);
		return mongoTemplate.find(q, InfiniteBuyLog.class);
	}

	// ─────────────────────────────────────────────
	//  내부
	// ─────────────────────────────────────────────
	private ZonedDateTime nextRunAt() {
		ZonedDateTime now = ZonedDateTime.now(NEW_YORK);
		ZonedDateTime next = now.with(RUN_TIME).withSecond(0).withNano(0);
		if (!next.isAfter(now)) next = next.plusDays(1);
		while (next.getDayOfWeek() == DayOfWeek.SATURDAY || next.getDayOfWeek() == DayOfWeek.SUNDAY) {
			next = next.plusDays(1);
		}
		return next;
	}

	private static String requireText(Object v, String name) {
		String s = v == null ? "" : String.valueOf(v).trim();
		if (s.isEmpty()) throw new IllegalArgumentException(name + " 값을 입력하세요.");
		return s;
	}

	private static BigDecimal requirePositive(Object v, String name) {
		BigDecimal d;
		try { d = new BigDecimal(String.valueOf(v).trim()); }
		catch (Exception e) { throw new IllegalArgumentException(name + " 값이 숫자가 아닙니다."); }
		if (d.signum() <= 0) throw new IllegalArgumentException(name + " 값은 0보다 커야 합니다.");
		return d;
	}
}
