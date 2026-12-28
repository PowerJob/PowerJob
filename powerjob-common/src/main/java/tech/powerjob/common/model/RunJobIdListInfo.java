package tech.powerjob.common.model;

import lombok.Data;

/**
 * @author wangzitong
 * @version 1.0.0
 * @ClassName
 * @Description
 * @createTime 2025年07月21日 14:23:05
 */
@Data
public class RunJobIdListInfo {
    private Long appId;
    private Long jobId;
    private String instanceParams;
    private Long delay;
}
