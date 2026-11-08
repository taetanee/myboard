package com.web.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.web.common.Const;
import com.web.common.MyException;
import com.web.common.util.CommonUtil;
import com.web.dto.wedding.ProductOrderDTO;
import com.web.dto.wedding.WeddingCustomerDTO;
import com.web.mapper.ProductOrderMapper;
import com.web.mapper.WeddingCustomerMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.util.HtmlUtils;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.regex.Matcher;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class WeddingPlatformService {

	@Autowired
	private WeddingCustomerMapper weddingCustomerMapper;

	@Autowired
	private ProductOrderMapper productOrderMapper;

	@Autowired
	private CommonUtil commonUtil;

	@Autowired
	private ObjectMapper objectMapper;

	@Value("${wedding.admin-key:}")
	private String configuredAdminKey;

	// 공유 미리보기에 쓸 프론트 index.html 주소
	@Value("${wedding.index-html-url:http://localhost:3000/}")
	private String indexHtmlUrl;

	private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

	private static final String UPLOAD_DIR = "C:/uploads/wedding/";

	private static final long SESSION_TTL_SECONDS = TimeUnit.DAYS.toSeconds(30);

	private static final String SESSION_KEY_PREFIX = "wedding:session:";

	// 헷갈리는 글자(0/o, 1/l/i)는 뺀 소문자+숫자
	private static final String SLUG_CHARS = "abcdefghjkmnpqrstuvwxyz23456789";

	private static final int SLUG_LENGTH = 10;

	private final SecureRandom secureRandom = new SecureRandom();

	// ───────────────────────── 인증 ─────────────────────────

	public Map<String, Object> login(String loginId, String password) throws Exception {
		if (CommonUtil.isEmptyOrNull(loginId) || CommonUtil.isEmptyOrNull(password)) {
			throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		}

		WeddingCustomerDTO customer = weddingCustomerMapper.findByLoginId(loginId);
		if (customer == null || !passwordEncoder.matches(password, customer.getPassword())) {
			throw new MyException(Const.LOGIN_FAILED_ERROR);
		}
		if (!"ACTIVE".equals(customer.getStatus())) {
			throw new MyException(Const.LOGIN_FAILED_ERROR);
		}

		String token = UUID.randomUUID().toString();
		commonUtil.setCache(SESSION_KEY_PREFIX + token, String.valueOf(customer.getIdx()), SESSION_TTL_SECONDS);

		Map<String, Object> result = new HashMap<>();
		result.put("token", token);
		result.put("customer", toCustomerView(customer));
		return result;
	}

	public void logout(String token) {
		if (!CommonUtil.isEmptyOrNull(token)) {
			commonUtil.setCache(SESSION_KEY_PREFIX + token, "", 1);
		}
	}

	public Map<String, Object> getMe(String token) throws Exception {
		WeddingCustomerDTO customer = requireAuth(token);
		Map<String, Object> result = toCustomerView(customer);
		result.put("invite", parseJsonOrEmpty(customer.getInviteJson()));
		result.put("video", parseJsonOrEmpty(customer.getVideoJson()));
		return result;
	}

	private WeddingCustomerDTO requireAuth(String token) throws Exception {
		if (CommonUtil.isEmptyOrNull(token)) {
			throw new MyException(Const.UNAUTHORIZED_ERROR);
		}
		String idxStr = commonUtil.getCache(SESSION_KEY_PREFIX + token);
		if (CommonUtil.isEmptyOrNull(idxStr)) {
			throw new MyException(Const.UNAUTHORIZED_ERROR);
		}
		WeddingCustomerDTO customer = weddingCustomerMapper.findByIdx(Long.valueOf(idxStr));
		if (customer == null) {
			throw new MyException(Const.UNAUTHORIZED_ERROR);
		}
		return customer;
	}

	private void requireAdmin(String adminKey) throws Exception {
		if (CommonUtil.isEmptyOrNull(configuredAdminKey) || !configuredAdminKey.equals(adminKey)) {
			throw new MyException(Const.FORBIDDEN_ADMIN_ERROR);
		}
	}

	private Map<String, Object> toCustomerView(WeddingCustomerDTO customer) {
		Map<String, Object> view = new HashMap<>();
		view.put("idx", customer.getIdx());
		view.put("loginId", customer.getLoginId());
		view.put("slug", customer.getSlug());
		view.put("customerName", customer.getCustomerName());
		view.put("phone", customer.getPhone());
		view.put("status", customer.getStatus());
		return view;
	}

	private Map<String, Object> parseJsonOrEmpty(String json) throws Exception {
		if (CommonUtil.isEmptyOrNull(json)) {
			return new HashMap<>();
		}
		return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
	}

	// ───────────────────────── 모바일 청첩장 ─────────────────────────

	public void saveInvite(String token, Map<String, Object> content) throws Exception {
		WeddingCustomerDTO customer = requireAuth(token);
		weddingCustomerMapper.updateInviteJson(customer.getIdx(), objectMapper.writeValueAsString(content));
	}

	public Map<String, Object> getInvitePublic(String slug) throws Exception {
		WeddingCustomerDTO customer = weddingCustomerMapper.findBySlug(slug);
		if (customer == null || !"ACTIVE".equals(customer.getStatus())) {
			throw new MyException(Const.NO_DATA_API_ERROR);
		}
		Map<String, Object> result = parseJsonOrEmpty(customer.getInviteJson());
		result.put("slug", customer.getSlug());
		return result;
	}

	// ───────────────────────── 공유 미리보기 (메타 태그) ─────────────────────────

	/**
	 * 카카오톡 등 링크 미리보기는 JS를 실행하지 않으므로,
	 * 프론트 index.html 을 받아 고객별 제목/설명/대표사진 메타 태그를 넣어서 돌려준다.
	 * nginx 가 /invite/{slug}, /dol/{slug} 요청을 이쪽으로 보낸다.
	 */
	public String buildShareHtml(String slug) {
		String template = fetchIndexHtml();
		try {
			WeddingCustomerDTO customer = weddingCustomerMapper.findBySlug(slug);
			if (customer == null || !"ACTIVE".equals(customer.getStatus())) {
				return template;
			}
			Map<String, Object> invite = parseJsonOrEmpty(customer.getInviteJson());
			boolean dol = "dol".equals(invite.get("eventType"));

			String title;
			String date;
			if (dol) {
				String baby = firstNonEmpty(str(invite, "babyShort"), str(invite, "babyName"));
				title = baby.isEmpty() ? "첫 번째 생일에 초대합니다" : baby + "의 첫 번째 생일에 초대합니다";
				date = formatShareDate(str(invite, "eventDate"));
			} else {
				String groom = str(invite, "groomShort");
				String bride = str(invite, "brideShort");
				title = groom.isEmpty() || bride.isEmpty() ? "결혼식에 초대합니다" : groom + " ♥ " + bride + " 결혼식에 초대합니다";
				date = formatShareDate(str(invite, "weddingDate"));
			}
			String venue = (str(invite, "venueName") + " " + str(invite, "venueHall")).trim();
			String description = String.join(" · ", nonEmpty(date, venue));
			if (description.isEmpty()) {
				description = dol ? "돌잔치 초대장" : "모바일 청첩장";
			}

			String image = null;
			Object gallery = invite.get("gallery");
			if (gallery instanceof List && !((List<?>) gallery).isEmpty()) {
				image = String.valueOf(((List<?>) gallery).get(0));
			}
			return injectMeta(template, title, description, image);
		} catch (Exception e) {
			log.warn("share html meta failed: slug={}", slug, e);
			return template;
		}
	}

	private String fetchIndexHtml() {
		try {
			HttpURLConnection conn = (HttpURLConnection) new URL(indexHtmlUrl).openConnection();
			conn.setConnectTimeout(3000);
			conn.setReadTimeout(5000);
			try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
				byte[] buf = new byte[8192];
				int n;
				while ((n = in.read(buf)) > 0) {
					out.write(buf, 0, n);
				}
				return new String(out.toByteArray(), StandardCharsets.UTF_8);
			}
		} catch (Exception e) {
			log.warn("index.html fetch failed: {}", indexHtmlUrl, e);
			// 프론트 서버를 못 읽으면 최소한 앱으로 넘어가는 빈 페이지라도 돌려준다
			return "<!doctype html><html><head><meta charset=\"utf-8\"/></head><body><script>location.replace('/');</script></body></html>";
		}
	}

	private String injectMeta(String html, String title, String description, String image) {
		StringBuilder tags = new StringBuilder()
				.append("<title>").append(HtmlUtils.htmlEscape(title)).append("</title>")
				.append("<meta name=\"description\" content=\"").append(HtmlUtils.htmlEscape(description)).append("\"/>")
				.append("<meta property=\"og:title\" content=\"").append(HtmlUtils.htmlEscape(title)).append("\"/>")
				.append("<meta property=\"og:description\" content=\"").append(HtmlUtils.htmlEscape(description)).append("\"/>");
		String result = html
				.replaceAll("(?is)<title>.*?</title>", "")
				.replaceAll("(?i)<meta\\s+name=\"description\"[^>]*>", "")
				.replaceAll("(?i)<meta\\s+property=\"og:(title|description)\"[^>]*>", "");
		if (image != null && !image.isEmpty()) {
			tags.append("<meta property=\"og:image\" content=\"").append(HtmlUtils.htmlEscape(image)).append("\"/>");
			result = result.replaceAll("(?i)<meta\\s+property=\"og:image\"[^>]*>", "");
		}
		return result.replaceFirst("(?i)</head>", Matcher.quoteReplacement(tags + "</head>"));
	}

	private String formatShareDate(String value) {
		if (CommonUtil.isEmptyOrNull(value)) {
			return "";
		}
		try {
			LocalDateTime d = LocalDateTime.parse(value.length() > 16 ? value.substring(0, 16) : value);
			String[] days = {"월", "화", "수", "목", "금", "토", "일"};
			int hour = d.getHour();
			return d.getYear() + "년 " + d.getMonthValue() + "월 " + d.getDayOfMonth() + "일 "
					+ days[d.getDayOfWeek().getValue() - 1] + "요일 "
					+ (hour < 12 ? "오전 " : "오후 ") + ((hour + 11) % 12 + 1) + "시"
					+ (d.getMinute() > 0 ? " " + d.getMinute() + "분" : "");
		} catch (Exception e) {
			return "";
		}
	}

	private static String str(Map<String, Object> map, String key) {
		Object v = map.get(key);
		return v == null ? "" : String.valueOf(v).trim();
	}

	private static String firstNonEmpty(String a, String b) {
		return a.isEmpty() ? b : a;
	}

	private static List<String> nonEmpty(String... values) {
		List<String> list = new ArrayList<>();
		for (String v : values) {
			if (!v.isEmpty()) {
				list.add(v);
			}
		}
		return list;
	}

	// ───────────────────────── 식전영상 ─────────────────────────

	public void saveVideo(String token, Map<String, Object> content) throws Exception {
		WeddingCustomerDTO customer = requireAuth(token);
		weddingCustomerMapper.updateVideoJson(customer.getIdx(), objectMapper.writeValueAsString(content));
	}

	public Map<String, Object> getVideoPublic(String slug) throws Exception {
		WeddingCustomerDTO customer = weddingCustomerMapper.findBySlug(slug);
		if (customer == null || !"ACTIVE".equals(customer.getStatus())) {
			throw new MyException(Const.NO_DATA_API_ERROR);
		}
		Map<String, Object> result = parseJsonOrEmpty(customer.getVideoJson());
		result.put("slug", customer.getSlug());
		return result;
	}

	// ───────────────────────── 이미지 업로드 ─────────────────────────

	public Map<String, Object> uploadImage(String token, MultipartFile file) throws Exception {
		WeddingCustomerDTO customer = requireAuth(token);
		if (file == null || file.isEmpty()) {
			throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		}

		String dirPath = UPLOAD_DIR + customer.getSlug() + "/";
		File uploadDir = new File(dirPath);
		if (!uploadDir.exists()) {
			uploadDir.mkdirs();
		}

		String originalName = file.getOriginalFilename();
		String ext = "";
		if (originalName != null && originalName.contains(".")) {
			ext = originalName.substring(originalName.lastIndexOf('.'));
		}
		String savedName = UUID.randomUUID().toString().substring(0, 12) + ext;
		file.transferTo(new File(dirPath + savedName));

		Map<String, Object> result = new HashMap<>();
		result.put("url", "/weddingPlatform/image?slug=" + customer.getSlug() + "&fileName=" + savedName);
		return result;
	}

	public File resolveImageFile(String slug, String fileName) throws Exception {
		File file = new File(UPLOAD_DIR + slug + "/" + fileName);
		if (!file.exists() || !file.isFile()) {
			throw new MyException(Const.NO_DATA_API_ERROR);
		}
		return file;
	}

	// ───────────────────────── 발주 신청 (종이청첩장/식권) ─────────────────────────

	public void createOrder(String token, Map<String, Object> param) throws Exception {
		WeddingCustomerDTO customer = requireAuth(token);

		String productType = (String) param.get("productType");
		if (CommonUtil.isEmptyOrNull(productType)
				|| !("PAPER_INVITATION".equals(productType) || "MEAL_TICKET".equals(productType))) {
			throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		}

		ProductOrderDTO dto = new ProductOrderDTO();
		dto.setCustomerIdx(customer.getIdx());
		dto.setProductType(productType);
		dto.setSampleCode((String) param.get("sampleCode"));
		Object quantity = param.get("quantity");
		dto.setQuantity(quantity == null ? 1 : Integer.valueOf(String.valueOf(quantity)));
		dto.setRecipientName((String) param.get("recipientName"));
		dto.setRecipientPhone((String) param.get("recipientPhone"));
		dto.setShippingAddr((String) param.get("shippingAddr"));
		dto.setMemo((String) param.get("memo"));
		dto.setStatus("REQUESTED");

		productOrderMapper.insertOrder(dto);
	}

	public List<ProductOrderDTO> listMyOrders(String token) throws Exception {
		WeddingCustomerDTO customer = requireAuth(token);
		return productOrderMapper.findByCustomerIdx(customer.getIdx());
	}

	// ───────────────────────── 관리자 ─────────────────────────

	public Map<String, Object> adminCreateCustomer(String adminKey, Map<String, Object> param) throws Exception {
		requireAdmin(adminKey);

		String loginId = (String) param.get("loginId");
		String password = (String) param.get("password");
		if (CommonUtil.isEmptyOrNull(loginId) || CommonUtil.isEmptyOrNull(password)) {
			throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		}
		if (weddingCustomerMapper.existsLoginId(loginId) > 0) {
			throw new MyException(Const.DUPLICATE_LOGIN_ID_ERROR);
		}

		// 공개 URL은 아이디로 추측할 수 없도록 난수로 만든다
		String slug;
		do {
			slug = randomSlug();
		} while (weddingCustomerMapper.existsSlug(slug) > 0);

		WeddingCustomerDTO dto = new WeddingCustomerDTO();
		dto.setLoginId(loginId);
		dto.setPassword(passwordEncoder.encode(password));
		dto.setSlug(slug);
		dto.setCustomerName((String) param.get("customerName"));
		dto.setPhone((String) param.get("phone"));
		dto.setNaverOrderNo((String) param.get("naverOrderNo"));
		dto.setStatus("ACTIVE");

		weddingCustomerMapper.insertCustomer(dto);

		Map<String, Object> result = new HashMap<>();
		result.put("idx", dto.getIdx());
		result.put("loginId", dto.getLoginId());
		result.put("slug", dto.getSlug());
		return result;
	}

	private String randomSlug() {
		StringBuilder sb = new StringBuilder(SLUG_LENGTH);
		for (int i = 0; i < SLUG_LENGTH; i++) {
			sb.append(SLUG_CHARS.charAt(secureRandom.nextInt(SLUG_CHARS.length())));
		}
		return sb.toString();
	}

	public List<ProductOrderDTO> adminListOrders(String adminKey) throws Exception {
		requireAdmin(adminKey);
		return productOrderMapper.findAll();
	}
}
