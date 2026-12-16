package com.web.service;

import com.web.common.Const;
import com.web.common.MyException;
import com.web.common.util.CommonUtil;
import com.web.dto.ledger.LedgerEntryDTO;
import com.web.dto.ledger.LedgerUserDTO;
import com.web.mapper.LedgerMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 공동 가계부 (프론트 /ledger).
 * 한 사람 = 계정 하나 (아이디 · 비밀번호 · 이름). 가계부(ledger_book) 하나를 여러 계정이 같이 쓴다:
 * 처음 가입한 사람이 가계부를 만들고, 같이 쓸 사람은 가입할 때 그 가계부의 초대 코드를 넣는다.
 * 내역은 가계부에 속하고 누가 적었는지 남긴다. 같은 가계부 사람은 서로의 내역을 보고 고칠 수 있다.
 * 로그인 유지는 마이페이지와 같은 방식: 무작위 토큰 → Redis (30일), 요청 헤더 X-Auth-Token.
 * 모든 내역 조회 · 수정 · 삭제는 로그인한 사람의 book_idx 로 묶어 다른 가계부는 보거나 고칠 수 없다.
 */
@Slf4j
@Service
public class LedgerService {

	@Autowired
	private LedgerMapper ledgerMapper;

	@Autowired
	private CommonUtil commonUtil;

	private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
	private final SecureRandom random = new SecureRandom();

	private static final String SESSION_KEY = "ledger:session:";        // + 토큰 → user idx
	private static final long SESSION_SECONDS = TimeUnit.DAYS.toSeconds(30);
	private static final String LOGIN_FAIL_KEY = "ledger:login_fail:";  // + 아이디 → 실패 횟수
	private static final int LOGIN_FAIL_MAX = 5;                        // 5번 틀리면 10분 잠금
	private static final long LOGIN_FAIL_SECONDS = 10 * 60;
	private static final String SIGNUP_KEY = "ledger:signup_count";     // 한 시간 동안 새 계정 수 (마구 만들기 막기)
	private static final int SIGNUP_MAX_PER_HOUR = 30;
	private static final String INVITE_FAIL_KEY = "ledger:invite_fail"; // 한 시간 동안 틀린 초대 코드 수 (코드 맞히기 막기)
	private static final int INVITE_FAIL_MAX_PER_HOUR = 30;
	private static final int BOOK_MAX_MEMBERS = 6;

	// 초대 코드: 헷갈리는 글자(0/O, 1/I/L)를 뺀 대문자 + 숫자 8자 (31^8 ≈ 8,500억 가지)
	private static final String INVITE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
	private static final int INVITE_LENGTH = 8;

	private static final Pattern COLOR = Pattern.compile("^#[0-9a-fA-F]{6}$");
	private static final Pattern LOGIN_ID = Pattern.compile("^[a-z0-9_]{4,20}$");
	private static final int PASSWORD_MIN = 8;
	private static final int PASSWORD_MAX = 72; // BCrypt 는 72바이트까지만 본다
	private static final int NAME_MAX = 20;
	private static final long AMOUNT_MAX = 1_000_000_000_000L;
	private static final int BULK_MAX = 2000;
	private static final int PAY_MAX = 30;      // 한 사람 결제수단 개수
	private static final int PAY_NAME_MAX = 30;
	private static final int CAT_MAX = 60;      // 공동분류 · 한 사람 개인분류 각각
	private static final int CAT_NAME_MAX = 30;
	// 가계부를 처음 열 때 공동분류로 넣는 기본 분류 (프론트 예전 기본 목록과 같다)
	private static final List<String> BASE_CATS = Arrays.asList("쇼핑", "경조사", "술", "편의점", "외식", "기타", "교통", "주유", "통신", "식대", "병원", "카페", "택시", "운동", "월세", "여행");

	// ───────────────────────── 계정 ─────────────────────────

	/**
	 * 가입. inviteCode 가 있으면 그 가계부에 들어가고, 없으면 새 가계부를 만든다.
	 */
	@Transactional
	public Map<String, Object> signup(String loginId, String password, String name, String inviteCode) throws Exception {
		loginId = loginId == null ? "" : loginId.trim().toLowerCase();
		name = name == null ? "" : name.trim();
		inviteCode = inviteCode == null ? "" : inviteCode.trim().toUpperCase().replaceAll("[^A-Z0-9]", "");
		if (!LOGIN_ID.matcher(loginId).matches() || password == null
				|| password.length() < PASSWORD_MIN || password.getBytes("UTF-8").length > PASSWORD_MAX
				|| name.isEmpty() || name.length() > NAME_MAX) {
			throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		}
		int count = parseInt(commonUtil.getCache(SIGNUP_KEY));
		if (count >= SIGNUP_MAX_PER_HOUR) throw new MyException(Const.TOO_MANY_ATTEMPTS_ERROR);
		if (ledgerMapper.existsLoginId(loginId) > 0) throw new MyException(Const.DUPLICATE_LOGIN_ID_ERROR);

		Long bookIdx;
		if (!inviteCode.isEmpty()) {
			int fails = parseInt(commonUtil.getCache(INVITE_FAIL_KEY));
			if (fails >= INVITE_FAIL_MAX_PER_HOUR) throw new MyException(Const.TOO_MANY_ATTEMPTS_ERROR);
			bookIdx = ledgerMapper.findBookByInviteCode(inviteCode);
			if (bookIdx == null) {
				commonUtil.setCache(INVITE_FAIL_KEY, String.valueOf(fails + 1), 60 * 60);
				throw new MyException(Const.INVALID_INVITE_CODE_ERROR);
			}
			if (ledgerMapper.listMembers(bookIdx).size() >= BOOK_MAX_MEMBERS) throw new MyException(Const.BOOK_FULL_ERROR);
		} else {
			bookIdx = createBook();
		}

		LedgerUserDTO user = new LedgerUserDTO();
		user.setLoginId(loginId);
		user.setPassword(passwordEncoder.encode(password));
		user.setName(name);
		user.setBookIdx(bookIdx);
		try {
			ledgerMapper.insertUser(user);
		} catch (DuplicateKeyException e) { // 같은 아이디로 동시에 가입한 경우
			throw new MyException(Const.DUPLICATE_LOGIN_ID_ERROR);
		}
		commonUtil.setCache(SIGNUP_KEY, String.valueOf(count + 1), 60 * 60);
		return session(user);
	}

	public Map<String, Object> login(String loginId, String password) throws Exception {
		loginId = loginId == null ? "" : loginId.trim().toLowerCase();
		if (loginId.isEmpty() || CommonUtil.isEmptyOrNull(password)) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		int fails = parseInt(commonUtil.getCache(LOGIN_FAIL_KEY + loginId));
		if (fails >= LOGIN_FAIL_MAX) throw new MyException(Const.TOO_MANY_ATTEMPTS_ERROR);

		LedgerUserDTO user = ledgerMapper.findUserByLoginId(loginId);
		if (user == null || !passwordEncoder.matches(password, user.getPassword())) {
			commonUtil.setCache(LOGIN_FAIL_KEY + loginId, String.valueOf(fails + 1), LOGIN_FAIL_SECONDS);
			throw new MyException(Const.LOGIN_FAILED_ERROR);
		}
		commonUtil.setCache(LOGIN_FAIL_KEY + loginId, "", 1);
		ensureBook(user);
		return session(user);
	}

	public void logout(String token) {
		if (!CommonUtil.isEmptyOrNull(token)) commonUtil.setCache(SESSION_KEY + token, "", 1);
	}

	/** 나 · 같이 쓰는 사람들 · 초대 코드 */
	public Map<String, Object> me(String token) throws Exception {
		return view(requireAuth(token));
	}

	public Map<String, Object> updateName(String token, String name) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		name = name == null ? "" : name.trim();
		if (name.isEmpty() || name.length() > NAME_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		ledgerMapper.updateUserName(user.getIdx(), name);
		user.setName(name);
		return view(user);
	}

	/** 내 색 바꾸기 (#RRGGBB, 빈 값이면 기본 색으로) */
	public Map<String, Object> updateColor(String token, String color) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		color = color == null ? "" : color.trim().toLowerCase();
		if (!color.isEmpty() && !COLOR.matcher(color).matches()) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		ledgerMapper.updateUserColor(user.getIdx(), color);
		user.setColor(color);
		return view(user);
	}

	private Map<String, Object> view(LedgerUserDTO user) {
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("id", user.getIdx());
		result.put("loginId", user.getLoginId());
		result.put("name", user.getName());
		result.put("color", user.getColor() == null ? "" : user.getColor());
		result.put("inviteCode", ledgerMapper.findInviteCode(user.getBookIdx()));
		result.put("members", ledgerMapper.listMembers(user.getBookIdx()));
		result.put("pays", ledgerMapper.listBookPays(user.getBookIdx())); // 같은 가계부 사람들의 결제수단 [{id, name, owner}]
		// 분류(catList)는 내역 목록(list)에서만 준다: 처음 채우기가 동시에 두 번 돌지 않게
		return result;
	}

	private Map<String, Object> session(LedgerUserDTO user) {
		String token = UUID.randomUUID().toString() + UUID.randomUUID().toString().replace("-", "");
		commonUtil.setCache(SESSION_KEY + token, String.valueOf(user.getIdx()), SESSION_SECONDS);
		Map<String, Object> result = view(user);
		result.put("token", token);
		return result;
	}

	private LedgerUserDTO requireAuth(String token) throws Exception {
		if (CommonUtil.isEmptyOrNull(token)) throw new MyException(Const.UNAUTHORIZED_ERROR);
		String idx = commonUtil.getCache(SESSION_KEY + token);
		if (CommonUtil.isEmptyOrNull(idx)) throw new MyException(Const.UNAUTHORIZED_ERROR);
		LedgerUserDTO user = ledgerMapper.findUserByIdx(Long.valueOf(idx));
		if (user == null) throw new MyException(Const.UNAUTHORIZED_ERROR);
		ensureBook(user);
		return user;
	}

	/** 공동 가계부 전에 가입한 계정: 자기 가계부를 하나 만들어 주고, 이름이 없으면 아이디로 */
	private void ensureBook(LedgerUserDTO user) throws Exception {
		if (CommonUtil.isEmptyOrNull(user.getName())) {
			ledgerMapper.updateUserName(user.getIdx(), user.getLoginId());
			user.setName(user.getLoginId());
		}
		if (user.getBookIdx() != null) return;
		synchronized (commonUtil.lockFor("ledger:ensure_book:" + user.getIdx())) {
			LedgerUserDTO fresh = ledgerMapper.findUserByIdx(user.getIdx());
			if (fresh.getBookIdx() == null) {
				Long bookIdx = createBook();
				ledgerMapper.updateUserBook(user.getIdx(), bookIdx);
				ledgerMapper.attachOrphanEntries(user.getIdx(), bookIdx);
				user.setBookIdx(bookIdx);
			} else {
				user.setBookIdx(fresh.getBookIdx());
			}
		}
	}

	private Long createBook() throws Exception {
		for (int i = 0; i < 10; i++) {
			StringBuilder code = new StringBuilder();
			for (int j = 0; j < INVITE_LENGTH; j++) code.append(INVITE_CHARS.charAt(random.nextInt(INVITE_CHARS.length())));
			if (ledgerMapper.existsInviteCode(code.toString()) > 0) continue;
			Map<String, Object> p = new HashMap<>();
			p.put("inviteCode", code.toString());
			try {
				ledgerMapper.insertBook(p);
			} catch (DuplicateKeyException e) {
				continue;
			}
			return ((Number) p.get("idx")).longValue();
		}
		throw new Exception("초대 코드를 만들지 못함");
	}

	// ───────────────────────── 결제수단 (사람마다, 같은 가계부 사람이면 서로 고칠 수 있다) ─────────────────────────

	/** 결제수단 주인: 같은 가계부 사람이 아니면 없는 것으로 */
	private Long payOwner(LedgerUserDTO user, Long id) throws MyException {
		Long owner = id == null ? null : ledgerMapper.findPayOwner(user.getBookIdx(), id);
		if (owner == null) throw new MyException(Const.NOT_FOUND_ERROR);
		return owner;
	}

	/** 결제수단 하나 더: ownerReq(같은 가계부 사람)의 목록, 없으면 내 목록. 돌려주는 값 = 같은 가계부 사람들의 결제수단 전체 [{id, name, owner}] */
	public List<Map<String, Object>> addPay(String token, String name, Long ownerReq) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		name = name == null ? "" : name.trim();
		if (name.isEmpty() || name.length() > PAY_NAME_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		final Long owner = ownerReq == null ? user.getIdx() : ownerReq;
		if (!owner.equals(user.getIdx())) {
			boolean member = ledgerMapper.listMembers(user.getBookIdx()).stream()
					.anyMatch(m -> m.get("id") instanceof Number && ((Number) m.get("id")).longValue() == owner);
			if (!member) throw new MyException(Const.NOT_FOUND_ERROR);
		}
		if (ledgerMapper.countPayName(owner, name) == 0) {
			if (ledgerMapper.listPays(owner).size() >= PAY_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
			Map<String, Object> p = new HashMap<>();
			p.put("userIdx", owner);
			p.put("name", name);
			ledgerMapper.insertPay(p);
		}
		return ledgerMapper.listBookPays(user.getBookIdx());
	}

	/**
	 * 결제수단 이름 바꾸기 (같은 가계부 사람 것이면 누구나). 그 사람의 다른 결제수단과 같은 이름이면 안 된다.
	 * 이미 적은 내역의 결제수단 글자는 그대로 남는다 (지우기와 같게)
	 */
	public List<Map<String, Object>> updatePay(String token, Long id, String name) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		final String newName = name == null ? "" : name.trim();
		if (id == null || newName.isEmpty() || newName.length() > PAY_NAME_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		Long owner = payOwner(user, id);
		boolean same = ledgerMapper.listPays(owner).stream()
				.anyMatch(p -> id.equals(((Number) p.get("id")).longValue()) && newName.equals(p.get("name")));
		if (!same) {
			if (ledgerMapper.countPayName(owner, newName) > 0) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
			if (ledgerMapper.updatePay(owner, id, newName) == 0) throw new MyException(Const.NOT_FOUND_ERROR);
		}
		return ledgerMapper.listBookPays(user.getBookIdx());
	}

	// ───────────────────────── 분류: 공동분류(가계부마다) + 개인분류(사람마다) ─────────────────────────

	/** 공동분류 + 같은 가계부 사람들의 개인분류 [{id, name, shared, owner}]. 공동분류가 한 번도 없었으면 기본 분류 + 지금까지 쓴 분류로 채운다 */
	private List<Map<String, Object>> listCatsOf(LedgerUserDTO user) {
		if (ledgerMapper.countCatsEver(user.getBookIdx()) == 0) {
			Set<String> names = new LinkedHashSet<>(BASE_CATS);
			for (String c : ledgerMapper.distinctCategories(user.getBookIdx())) {
				if (c != null && !c.trim().isEmpty() && c.trim().length() <= CAT_NAME_MAX) names.add(c.trim());
			}
			int n = 0;
			for (String name : names) {
				if (n++ >= CAT_MAX) break;
				Map<String, Object> p = new HashMap<>();
				p.put("bookIdx", user.getBookIdx());
				p.put("owner", 0L);
				p.put("name", name);
				ledgerMapper.insertCat(p);
			}
		}
		return ledgerMapper.listCats(user.getBookIdx(), user.getIdx());
	}

	private String catName(String name) throws MyException {
		name = name == null ? "" : name.trim();
		if (name.isEmpty() || name.length() > CAT_NAME_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		return name;
	}

	/** 분류 하나 더. shared = true 면 공동분류(같이 쓰는 사람 모두), 아니면 개인분류: ownerReq(같은 가계부 사람)의 목록, 없으면 내 목록.
	 *  같은 묶음 안에서 같은 이름은 안 된다 */
	public List<Map<String, Object>> addCat(String token, String name, boolean shared, Long ownerReq) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		String n = catName(name);
		final Long owner = shared ? 0L : ownerReq == null ? user.getIdx() : ownerReq;
		if (!shared && !owner.equals(user.getIdx())) {
			boolean member = ledgerMapper.listMembers(user.getBookIdx()).stream()
					.anyMatch(m -> m.get("id") instanceof Number && ((Number) m.get("id")).longValue() == owner);
			if (!member) throw new MyException(Const.NOT_FOUND_ERROR);
		}
		if (ledgerMapper.countCatName(user.getBookIdx(), owner, n) > 0) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		boolean full = listCatsOf(user).stream()
				.filter(c -> c.get("owner") instanceof Number && ((Number) c.get("owner")).longValue() == owner).count() >= CAT_MAX;
		if (full) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		Map<String, Object> p = new HashMap<>();
		p.put("bookIdx", user.getBookIdx());
		p.put("owner", owner);
		p.put("name", n);
		ledgerMapper.insertCat(p);
		return listCatsOf(user);
	}

	private static boolean isShared(Object v) {
		return v instanceof Boolean ? (Boolean) v : v instanceof Number && ((Number) v).intValue() != 0;
	}

	/** 분류 이름 바꾸기 (공동분류도 개인분류도 같은 가계부 사람이면 누구나). 이미 적은 내역의 분류 글자는 그대로 */
	public List<Map<String, Object>> updateCat(String token, Long id, String name) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		final String n = catName(name);
		if (id == null) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		Long owner = ledgerMapper.findCatOwner(user.getBookIdx(), user.getIdx(), id);
		if (owner == null) throw new MyException(Const.NOT_FOUND_ERROR);
		boolean same = listCatsOf(user).stream()
				.anyMatch(c -> id.equals(((Number) c.get("id")).longValue()) && n.equals(c.get("name")));
		if (!same) {
			if (ledgerMapper.countCatName(user.getBookIdx(), owner, n) > 0) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
			if (ledgerMapper.updateCat(user.getBookIdx(), user.getIdx(), id, n) == 0) throw new MyException(Const.NOT_FOUND_ERROR);
		}
		return listCatsOf(user);
	}

	/** 분류 지우기 (공동분류도 개인분류도 같은 가계부 사람이면 누구나). 이미 적은 내역의 분류 글자는 그대로 */
	public List<Map<String, Object>> deleteCat(String token, Long id) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		if (id == null || ledgerMapper.deleteCat(user.getBookIdx(), user.getIdx(), id) == 0) throw new MyException(Const.NOT_FOUND_ERROR);
		return listCatsOf(user);
	}

	/** 결제수단 지우기 (같은 가계부 사람 것이면 누구나. 이미 적은 내역의 결제수단 글자는 그대로 남는다) */
	public List<Map<String, Object>> deletePay(String token, Long id) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		Long owner = payOwner(user, id);
		if (ledgerMapper.deletePay(owner, id) == 0) throw new MyException(Const.NOT_FOUND_ERROR);
		return ledgerMapper.listBookPays(user.getBookIdx());
	}

	// ───────────────────────── 한 달 예산 (가계부마다) ─────────────────────────

	private static final int BUDGET_MAX = 200;      // 항목 수
	private static final int BUDGET_NAME_MAX = 30;

	/** { items: [{group, name, amount(원)}] } 저장한 순서대로. 아직 없으면 빈 목록 */
	public Map<String, Object> getBudget(String token) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("items", ledgerMapper.listBudget(user.getBookIdx()));
		return result;
	}

	/**
	 * 예산 저장: 받은 목록으로 통째로 바꾼다. 묶음 이름이 없거나, 항목 이름도 금액도 없는 줄은 뺀다.
	 * 같은 가계부 사람 모두 같은 예산을 본다
	 */
	@Transactional
	public Map<String, Object> saveBudget(String token, List<Map<String, Object>> list) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		if (list == null || list.size() > BUDGET_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		List<Map<String, Object>> rows = new ArrayList<>();
		for (Map<String, Object> p : list) {
			if (p == null) continue;
			String group = p.get("group") == null ? "" : String.valueOf(p.get("group")).trim();
			String name = p.get("name") == null ? "" : String.valueOf(p.get("name")).trim();
			String digits = p.get("amount") == null ? "" : String.valueOf(p.get("amount")).replaceAll("[^0-9]", "");
			if (digits.length() > 15) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
			long amount = digits.isEmpty() ? 0 : Long.parseLong(digits);
			if (group.isEmpty() || (name.isEmpty() && amount == 0)) continue;
			if (group.length() > BUDGET_NAME_MAX || name.length() > BUDGET_NAME_MAX || amount > AMOUNT_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
			Map<String, Object> r = new HashMap<>();
			r.put("group", group);
			r.put("name", name);
			r.put("amount", amount);
			r.put("sort", rows.size());
			rows.add(r);
		}
		ledgerMapper.deleteBudget(user.getBookIdx());
		if (!rows.isEmpty()) ledgerMapper.insertBudget(user.getBookIdx(), rows);
		return getBudget(token);
	}

	// ───────────────────────── 내역 ─────────────────────────

	/** 한 달 내역 + 같이 쓰는 사람들 + 지금까지 쓴 항목 · 결제수단 (입력 버튼용, 많이 쓴 순) */
	public Map<String, Object> list(String token, String month) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		YearMonth ym;
		try {
			ym = YearMonth.parse(month);
		} catch (Exception e) {
			throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		}
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("month", ym.toString());
		result.put("entries", ledgerMapper.listEntries(user.getBookIdx(), ym.atDay(1).toString(), ym.plusMonths(1).atDay(1).toString()));
		result.put("members", ledgerMapper.listMembers(user.getBookIdx()));
		result.put("cats", ledgerMapper.distinctCategories(user.getBookIdx()));
		result.put("pays", ledgerMapper.distinctPays(user.getBookIdx())); // 가계부에서 쓰인 결제수단 (거르기용)
		result.put("myPays", ledgerMapper.listBookPays(user.getBookIdx())); // 같은 가계부 사람들의 결제수단 [{id, name, owner}] (입력용)
		result.put("catList", listCatsOf(user));                         // 분류: 공동분류 + 내 개인분류 [{id, name, shared}]. 같이 쓰는 사람이 바꾼 공동분류도 달을 옮기면 보인다
		return result;
	}

	public LedgerEntryDTO create(String token, Map<String, Object> param) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		LedgerEntryDTO e = toEntry(param);
		e.setBookIdx(user.getBookIdx());
		e.setBy(user.getIdx());
		ledgerMapper.insertEntry(e);
		return e;
	}

	/** 이 브라우저에만 있던 내역을 한꺼번에 옮길 때 (적은 사람 = 옮기는 사람) */
	@Transactional
	public Map<String, Object> createBulk(String token, List<Map<String, Object>> list) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		if (list == null || list.isEmpty() || list.size() > BULK_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		List<LedgerEntryDTO> entries = new ArrayList<>();
		for (Map<String, Object> p : list) entries.add(toEntry(p)); // 하나라도 틀리면 하나도 안 넣는다
		for (LedgerEntryDTO e : entries) {
			e.setBookIdx(user.getBookIdx());
			e.setBy(user.getIdx());
			ledgerMapper.insertEntry(e);
		}
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("count", entries.size());
		return result;
	}

	/** 같은 가계부 사람이면 누구 내역이든 고칠 수 있다 (적은 사람은 그대로) */
	public LedgerEntryDTO update(String token, Long id, Map<String, Object> param) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		LedgerEntryDTO e = toEntry(param);
		e.setId(id);
		e.setBookIdx(user.getBookIdx());
		if (id == null || ledgerMapper.updateEntry(e) == 0) throw new MyException(Const.NOT_FOUND_ERROR);
		e.setBy(null); // 화면은 원래 적은 사람을 그대로 둔다
		return e;
	}

	public void delete(String token, Long id) throws Exception {
		LedgerUserDTO user = requireAuth(token);
		if (id == null || ledgerMapper.deleteEntry(user.getBookIdx(), id) == 0) throw new MyException(Const.NOT_FOUND_ERROR);
	}

	private LedgerEntryDTO toEntry(Map<String, Object> p) throws Exception {
		if (p == null) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		LedgerEntryDTO e = new LedgerEntryDTO();
		String date = str(p.get("date"));
		try {
			LocalDate d = LocalDate.parse(date);
			if (d.getYear() < 1900 || d.getYear() > 2999) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
			e.setDate(d.toString());
		} catch (DateTimeParseException ex) {
			throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		}
		Object amount = p.get("amount");
		long a;
		try {
			a = amount instanceof Number ? ((Number) amount).longValue() : Long.parseLong(str(amount).replace(",", ""));
		} catch (NumberFormatException ex) {
			throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		}
		if (a < 0 || a > AMOUNT_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR); // 0원도 된다
		e.setAmount(a);
		e.setMemo(limited(p.get("memo"), 200, false));
		e.setKind(limited(p.get("kind"), 20, true));
		e.setCatGroup(limited(p.get("catGroup"), 30, false)); // 공동분류 묶음 (한 달 예산의 묶음)
		e.setCat(limited(p.get("cat"), 30, false));            // 공동분류 항목 (한 달 예산의 항목). 없어도 된다
		e.setMyCat(limited(p.get("myCat"), 30, false));
		e.setPay(limited(p.get("pay"), 30, false));
		e.setNote(limited(p.get("note"), 500, false));
		return e;
	}

	private static String str(Object o) {
		return o == null ? "" : String.valueOf(o).trim();
	}

	private static String limited(Object o, int max, boolean required) throws MyException {
		String s = str(o);
		if ((required && s.isEmpty()) || s.length() > max) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		return s;
	}

	private static int parseInt(String s) {
		try {
			return CommonUtil.isEmptyOrNull(s) ? 0 : Integer.parseInt(s);
		} catch (NumberFormatException e) {
			return 0;
		}
	}
}
