package com.web.service.infinitebuy;

import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * 무한매수법 V2.2 주문 계획 계산 (외부 호출 없는 순수 로직)
 *
 * 1회 매수금 = 원금 / 분할수,  T = (평단 × 보유수량) / 1회 매수금
 *  - 보유 0     : 1회분 큰수 LOC 매수 (전일종가 + firstBuyPremiumPct%)
 *  - 전반전 T < 분할수/2 : 0.5회분 평단 LOC + 0.5회분 큰수 LOC (1/4 매도가 - 0.01)
 *  - 후반전 T ≤ 분할수-1 : 1회분 평단 LOC
 *  - 소진   T > 분할수-1 : 매수 중단 (exhaustedAction=QUARTER_MOC면 1/4 MOC 매도)
 * 매도 (보유 시 매일): 1/4 평단+quarterSellPct% LOC, 3/4 평단+targetPct% 지정가
 */
public class InfiniteBuyStrategy {

	public static final String PHASE_FIRST       = "FIRST";
	public static final String PHASE_FIRST_HALF  = "FIRST_HALF";
	public static final String PHASE_SECOND_HALF = "SECOND_HALF";
	public static final String PHASE_EXHAUSTED   = "EXHAUSTED";

	public static final String SIDE_BUY  = "BUY";
	public static final String SIDE_SELL = "SELL";

	public static final String TYPE_LOC   = "LOC";
	public static final String TYPE_LIMIT = "LIMIT";
	public static final String TYPE_MOC   = "MOC";

	private static final BigDecimal CENT    = new BigDecimal("0.01");
	private static final BigDecimal HUNDRED = new BigDecimal("100");

	@Getter @Setter
	public static class PlannedOrder {
		private String side;
		private String type;
		private int qty;
		private BigDecimal price; // MOC면 null
		private String label;

		PlannedOrder(String side, String type, int qty, BigDecimal price, String label) {
			this.side = side; this.type = type; this.qty = qty; this.price = price; this.label = label;
		}
	}

	@Getter @Setter
	public static class Plan {
		private BigDecimal unit;
		private BigDecimal t;
		private String phase;
		private List<PlannedOrder> orders = new ArrayList<>();
		private List<String> warnings = new ArrayList<>();
	}

	/**
	 * @param qty         보유 수량
	 * @param sellableQty 주문 가능 수량
	 * @param avgPrice    평단가 (보유 0이면 무시)
	 * @param prevClose   전일 종가
	 */
	public static Plan plan(InfiniteBuyConfig cfg, int qty, int sellableQty, BigDecimal avgPrice, BigDecimal prevClose) {
		Plan plan = new Plan();
		BigDecimal unit = cfg.getPrincipal().divide(BigDecimal.valueOf(cfg.getSplits()), 2, RoundingMode.FLOOR);
		plan.setUnit(unit);

		if (unit.signum() <= 0) {
			plan.setT(BigDecimal.ZERO);
			plan.setPhase(PHASE_FIRST);
			plan.getWarnings().add("원금이 설정되지 않았습니다.");
			return plan;
		}

		if (qty <= 0) {
			plan.setT(BigDecimal.ZERO);
			plan.setPhase(PHASE_FIRST);
			BigDecimal limit = ceil2(pct(prevClose, cfg.getFirstBuyPremiumPct()));
			addBuy(plan, unit, prevClose, limit, TYPE_LOC, "첫 매수 (큰수 LOC)");
			return plan;
		}

		BigDecimal t = avgPrice.multiply(BigDecimal.valueOf(qty)).divide(unit, 2, RoundingMode.HALF_UP);
		plan.setT(t);

		BigDecimal half     = BigDecimal.valueOf(cfg.getSplits()).divide(new BigDecimal("2"), 2, RoundingMode.HALF_UP);
		BigDecimal lastSlot = BigDecimal.valueOf(cfg.getSplits() - 1);
		BigDecimal avgLimit     = floor2(avgPrice);
		BigDecimal quarterPrice = ceil2(pct(avgPrice, cfg.getQuarterSellPct()));
		BigDecimal targetPrice  = ceil2(pct(avgPrice, cfg.getTargetPct()));

		boolean exhausted = t.compareTo(lastSlot) > 0;

		// ── 매수 ──
		if (exhausted) {
			plan.setPhase(PHASE_EXHAUSTED);
			plan.getWarnings().add("분할 매수금을 모두 소진해 매수를 중단합니다.");
		} else if (t.compareTo(half) < 0) {
			plan.setPhase(PHASE_FIRST_HALF);
			BigDecimal halfUnit = unit.divide(new BigDecimal("2"), 2, RoundingMode.FLOOR);
			BigDecimal bigLimit = quarterPrice.subtract(CENT); // 1/4 매도 LOC와 동시 체결 방지
			addBuy(plan, halfUnit, avgLimit, avgLimit, TYPE_LOC, "평단 LOC (0.5회분)");
			addBuy(plan, halfUnit, bigLimit, bigLimit, TYPE_LOC, "큰수 LOC (0.5회분)");
		} else {
			plan.setPhase(PHASE_SECOND_HALF);
			addBuy(plan, unit, avgLimit, avgLimit, TYPE_LOC, "평단 LOC (1회분)");
		}

		// ── 매도 ──
		int quarter = sellableQty / 4;
		int rest    = sellableQty - quarter;
		if (quarter > 0) {
			if (exhausted && InfiniteBuyConfig.EXHAUSTED_QUARTER_MOC.equals(cfg.getExhaustedAction())) {
				plan.getOrders().add(new PlannedOrder(SIDE_SELL, TYPE_MOC, quarter, null, "쿼터손절 MOC (1/4)"));
			} else {
				plan.getOrders().add(new PlannedOrder(SIDE_SELL, TYPE_LOC, quarter, quarterPrice,
						"평단+" + cfg.getQuarterSellPct().stripTrailingZeros().toPlainString() + "% LOC (1/4)"));
			}
		}
		if (rest > 0) {
			plan.getOrders().add(new PlannedOrder(SIDE_SELL, TYPE_LIMIT, rest, targetPrice,
					"평단+" + cfg.getTargetPct().stripTrailingZeros().toPlainString() + "% 지정가 (3/4)"));
		}
		if (sellableQty < qty) {
			plan.getWarnings().add("주문 가능 수량(" + sellableQty + ")이 보유 수량(" + qty + ")보다 적습니다. 미체결 주문이 남아 있는지 확인하세요.");
		}
		return plan;
	}

	// 수량은 기준가(sizingPrice)로 계산하고, 주문은 limit 가격으로 낸다
	private static void addBuy(Plan plan, BigDecimal amount, BigDecimal sizingPrice, BigDecimal limit, String type, String label) {
		if (sizingPrice == null || sizingPrice.signum() <= 0) {
			plan.getWarnings().add(label + ": 기준 가격이 없어 건너뜁니다.");
			return;
		}
		int q = amount.divide(sizingPrice, 0, RoundingMode.FLOOR).intValue();
		if (q <= 0) {
			plan.getWarnings().add(label + ": 매수금 $" + amount + "로 1주도 살 수 없어 건너뜁니다. 원금을 늘리세요.");
			return;
		}
		plan.getOrders().add(new PlannedOrder(SIDE_BUY, type, q, limit, label));
	}

	private static BigDecimal pct(BigDecimal base, BigDecimal pct) {
		return base.multiply(BigDecimal.ONE.add(pct.divide(HUNDRED, 6, RoundingMode.HALF_UP)));
	}

	private static BigDecimal floor2(BigDecimal v) { return v.setScale(2, RoundingMode.FLOOR); }
	private static BigDecimal ceil2(BigDecimal v)  { return v.setScale(2, RoundingMode.CEILING); }
}
