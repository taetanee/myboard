package com.web.mapper;

import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Map;

/** 투자 마인드 추천 영상 (market_video) */
@Mapper
public interface MarketVideoMapper {

	/** 보이는 영상(del_yn = 'N'), 넣은 순: [{id, shorts, sec, title, channel, tags}] */
	List<Map<String, Object>> listVideos();
}
