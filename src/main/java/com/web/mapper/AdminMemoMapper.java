package com.web.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/** 관리자 메모 (admin_memo) */
@Mapper
public interface AdminMemoMapper {

	/** 지우지 않은 메모, 새로 쓴 순: [{idx, content, date}] */
	List<Map<String, Object>> listMemos();

	int insertMemo(@Param("content") String content);

	int updateMemo(@Param("idx") long idx, @Param("content") String content);

	int deleteMemo(@Param("idx") long idx);
}
