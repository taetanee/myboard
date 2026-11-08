package com.web.service.infinitebuy;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class InfiniteBuyStrategyTest {

	private static InfiniteBuyConfig config(String principal) {
		InfiniteBuyConfig cfg = new InfiniteBuyConfig();
		cfg.setPrincipal(new BigDecimal(principal));
		return cfg; // 40분할, 목표 10%, 1/4 매도 5%, 첫 매수 15%
	}

	private static BigDecimal d(String v) { return new BigDecimal(v); }

	@Test
	public void 보유_0주면_1회분_큰수_LOC_첫매수() {
		InfiniteBuyStrategy.Plan p = InfiniteBuyStrategy.plan(config("40000"), 0, 0, BigDecimal.ZERO, d("50.00"));

		assertEquals(InfiniteBuyStrategy.PHASE_FIRST, p.getPhase());
		assertEquals(0, d("1000.00").compareTo(p.getUnit()));
		assertEquals(1, p.getOrders().size());
		InfiniteBuyStrategy.PlannedOrder o = p.getOrders().get(0);
		assertEquals("BUY", o.getSide());
		assertEquals("LOC", o.getType());
		assertEquals(20, o.getQty());                         // 1000 / 50
		assertEquals(0, d("57.50").compareTo(o.getPrice()));  // 50 × 1.15
	}

	@Test
	public void 전반전은_평단LOC_큰수LOC_절반씩_그리고_쿼터_지정가_매도() {
		// 평단 50, 100주 → 매입 5000 / 1회 1000 = T 5
		InfiniteBuyStrategy.Plan p = InfiniteBuyStrategy.plan(config("40000"), 100, 100, d("50.00"), d("49.00"));

		assertEquals(InfiniteBuyStrategy.PHASE_FIRST_HALF, p.getPhase());
		assertEquals(0, d("5.00").compareTo(p.getT()));
		List<InfiniteBuyStrategy.PlannedOrder> o = p.getOrders();
		assertEquals(4, o.size());

		assertEquals(10, o.get(0).getQty());                        // 500 / 50
		assertEquals(0, d("50.00").compareTo(o.get(0).getPrice())); // 평단 LOC
		assertEquals(0, d("52.49").compareTo(o.get(1).getPrice())); // 52.50 - 0.01
		assertEquals(9, o.get(1).getQty());                         // 500 / 52.49

		assertEquals("SELL", o.get(2).getSide());
		assertEquals("LOC", o.get(2).getType());
		assertEquals(25, o.get(2).getQty());
		assertEquals(0, d("52.50").compareTo(o.get(2).getPrice()));
		assertEquals("LIMIT", o.get(3).getType());
		assertEquals(75, o.get(3).getQty());
		assertEquals(0, d("55.00").compareTo(o.get(3).getPrice()));
	}

	@Test
	public void 큰수_매수가는_쿼터_매도가보다_항상_낮다() {
		InfiniteBuyStrategy.Plan p = InfiniteBuyStrategy.plan(config("40000"), 37, 37, d("41.237"), d("40.00"));
		BigDecimal bigBuy = p.getOrders().get(1).getPrice();
		BigDecimal quarterSell = p.getOrders().get(2).getPrice();
		assertTrue(bigBuy.compareTo(quarterSell) < 0);
	}

	@Test
	public void 후반전은_1회분_평단_LOC() {
		// 평단 50, 500주 → T 25
		InfiniteBuyStrategy.Plan p = InfiniteBuyStrategy.plan(config("40000"), 500, 500, d("50.00"), d("48.00"));

		assertEquals(InfiniteBuyStrategy.PHASE_SECOND_HALF, p.getPhase());
		InfiniteBuyStrategy.PlannedOrder buy = p.getOrders().get(0);
		assertEquals(20, buy.getQty());
		assertEquals(0, d("50.00").compareTo(buy.getPrice()));
		assertEquals(3, p.getOrders().size()); // 매수 1 + 매도 2
	}

	@Test
	public void 소진되면_매수_중단_HOLD() {
		// T 39.5 > 39
		InfiniteBuyStrategy.Plan p = InfiniteBuyStrategy.plan(config("40000"), 790, 790, d("50.00"), d("40.00"));

		assertEquals(InfiniteBuyStrategy.PHASE_EXHAUSTED, p.getPhase());
		assertTrue(p.getOrders().stream().noneMatch(o -> "BUY".equals(o.getSide())));
		assertEquals("LOC", p.getOrders().get(0).getType());
	}

	@Test
	public void 소진_쿼터손절_설정이면_1_4_MOC_매도() {
		InfiniteBuyConfig cfg = config("40000");
		cfg.setExhaustedAction(InfiniteBuyConfig.EXHAUSTED_QUARTER_MOC);
		InfiniteBuyStrategy.Plan p = InfiniteBuyStrategy.plan(cfg, 790, 790, d("50.00"), d("40.00"));

		InfiniteBuyStrategy.PlannedOrder q = p.getOrders().get(0);
		assertEquals("MOC", q.getType());
		assertEquals(197, q.getQty());
		assertNull(q.getPrice());
		assertEquals(593, p.getOrders().get(1).getQty());
	}

	@Test
	public void 원금이_작아_1주도_못사면_경고만() {
		InfiniteBuyStrategy.Plan p = InfiniteBuyStrategy.plan(config("1000"), 0, 0, BigDecimal.ZERO, d("50.00"));
		assertTrue(p.getOrders().isEmpty());
		assertFalse(p.getWarnings().isEmpty());
	}

	@Test
	public void 보유_4주_미만이면_전량_지정가_매도() {
		InfiniteBuyStrategy.Plan p = InfiniteBuyStrategy.plan(config("40000"), 3, 3, d("50.00"), d("50.00"));
		long sells = p.getOrders().stream().filter(o -> "SELL".equals(o.getSide())).count();
		assertEquals(1, sells);
		assertEquals(3, p.getOrders().get(p.getOrders().size() - 1).getQty());
	}
}
