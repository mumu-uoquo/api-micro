package com.uoquo.platform.common.utils;

import com.uoquo.mybatis.page.CursorDirection;
import com.uoquo.mybatis.page.SortOrder;
import com.uoquo.utils.StringUtil;
import com.uoquo.web.mybatis.page.PageHelper;
import com.uoquo.web.param.PageRequest;

/**
 * 游标分页工具：以主表 id 作为游标列，按 id 降序（最新的记录在前）。
 * <p>
 * 翻页方向由入参决定：传 nextCursor 向后翻页；只传 prevCursor 向前翻页；都不传或 nextCursor 为空字符串时从头开始。
 * 调用后直接执行 Mapper 查询即可，游标条件、ORDER BY、LIMIT 由插件注入。
 */
public final class CursorPageUtils {

    /**
     * 单页最大条数
     */
    public static final int MAX_PAGE_SIZE = 100;

    /**
     * 游标列（主表主键）
     */
    private static final String ID_COLUMN = "id";

    private CursorPageUtils() {
    }

    /**
     * 为接下来的查询开启游标分页（按 id 降序）。
     * @param param 分页入参，使用 pageSize、nextCursor、prevCursor，忽略 pageNum
     */
    public static void startDescById(PageRequest param) {
        int size = Math.max(1, Math.min(param.getPageSize(), MAX_PAGE_SIZE));
        String next = param.getNextCursor();
        String prev = param.getPrevCursor();
        // 同时传入时优先 nextCursor，与 PageRequest 的约定一致
        if (StringUtil.isNull(next) && StringUtil.notNull(prev)) {
            PageHelper.startCursor(size, SortOrder.DESC, CursorDirection.PREV, prev, ID_COLUMN);
        } else {
            PageHelper.startCursor(size, SortOrder.DESC, CursorDirection.NEXT, next, ID_COLUMN);
        }
    }
}
