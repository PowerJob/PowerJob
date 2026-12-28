package tech.powerjob.common.model;

import lombok.Data;

import java.util.List;

/**
 * @author wangzitong
 * @version 1.0.0
 * @ClassName
 * @Description
 * @createTime 2025年07月21日 14:30:51
 */
@Data
public class RetryInstanceListInfo {
    private Long appId;
    private List<Long> instanceIdList;
}
