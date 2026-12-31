package com.web.service;

import com.web.mapper.MarketVideoMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;

/** 투자 마인드 추천 영상 (market_video) 목록. 추가 · 삭제는 DB 에서 직접 한다 (sql/market_video_schema.sql 설명 참고) */
@Service
public class MarketVideoService {

	@Autowired
	private MarketVideoMapper marketVideoMapper;

	/** 보이는 영상, 넣은 순: [{id, shorts(boolean), sec, title, channel, tags([])}] */
	public List<Map<String, Object>> listVideos() {
		List<Map<String, Object>> out = new ArrayList<>();
		for (Map<String, Object> row : marketVideoMapper.listVideos()) {
			Map<String, Object> v = new LinkedHashMap<>();
			v.put("id", row.get("id"));
			v.put("shorts", "Y".equals(row.get("shorts")));
			v.put("sec", row.get("sec"));
			v.put("title", row.get("title"));
			v.put("channel", row.get("channel"));
			String tags = (String) row.get("tags");
			v.put("tags", tags == null || tags.isEmpty() ? Collections.emptyList() : Arrays.asList(tags.split(",")));
			out.add(v);
		}
		return out;
	}
}
