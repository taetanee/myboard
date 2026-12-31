package com.web.service;

import com.web.common.Const;
import com.web.common.MyException;
import com.web.common.util.CommonUtil;
import com.web.mapper.AdminMemoMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/**
 * 관리자 메모 (admin_memo). 보기 · 쓰기 모두 관리자만.
 * 관리자 확인: 요청 헤더 X-Admin-Key 가 market.admin-key 와 같아야 한다.
 * 어디서 틀렸든 합쳐서 10번이면 10분 동안 모든 컴퓨터에서 막는다 (이미 들어와 있던 곳도, 비밀번호가 맞아도)
 */
@Service
public class AdminMemoService {

	private static final String FAIL_KEY = "admin_memo:fail";
	private static final int FAIL_LIMIT = 10;
	private static final long FAIL_SECONDS = 10 * 60;
	private static final int CONTENT_MAX = 10000;

	@Value("${market.admin-key:}")
	private String configuredAdminKey;

	@Autowired
	private AdminMemoMapper adminMemoMapper;

	@Autowired
	private CommonUtil commonUtil;

	public List<Map<String, Object>> list(String adminKey) throws Exception {
		requireAdmin(adminKey);
		return adminMemoMapper.listMemos();
	}

	/** 결과: 메모 목록 (고치기 · 지우기도 같다) */
	public List<Map<String, Object>> add(String adminKey, Map<String, Object> param) throws Exception {
		requireAdmin(adminKey);
		adminMemoMapper.insertMemo(validContent(param));
		return adminMemoMapper.listMemos();
	}

	public List<Map<String, Object>> update(String adminKey, long idx, Map<String, Object> param) throws Exception {
		requireAdmin(adminKey);
		if (adminMemoMapper.updateMemo(idx, validContent(param)) == 0) throw new MyException(Const.NOT_FOUND_ERROR);
		return adminMemoMapper.listMemos();
	}

	public List<Map<String, Object>> remove(String adminKey, long idx) throws Exception {
		requireAdmin(adminKey);
		adminMemoMapper.deleteMemo(idx);
		return adminMemoMapper.listMemos();
	}

	private static String validContent(Map<String, Object> param) throws Exception {
		Object o = param.get("content");
		String content = o == null ? "" : String.valueOf(o).trim();
		if (content.isEmpty() || content.length() > CONTENT_MAX) throw new MyException(Const.NOT_INVALID_PARAM_ERROR);
		return content;
	}

	private void requireAdmin(String adminKey) throws Exception {
		String fails = commonUtil.getCache(FAIL_KEY);
		if (fails != null && Long.parseLong(fails) >= FAIL_LIMIT) throw new MyException(Const.TOO_MANY_ATTEMPTS_ERROR);
		boolean ok = !CommonUtil.isEmptyOrNull(configuredAdminKey) && adminKey != null
				&& MessageDigest.isEqual(configuredAdminKey.getBytes(StandardCharsets.UTF_8), adminKey.getBytes(StandardCharsets.UTF_8));
		if (!ok) {
			commonUtil.incrWithin(FAIL_KEY, FAIL_SECONDS);
			throw new MyException(Const.FORBIDDEN_ADMIN_ERROR);
		}
	}
}
