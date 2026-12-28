package tech.powerjob.common.model;

import lombok.Data;

import java.util.List;

/**
 * @author wangzitong
 * @version 1.0.0
 * @ClassName
 * @Description 用于任务批量启动，停止，删除接口请求体
 * @createTime 2025年07月21日 11:58:07
 */
@Data
public class JobIdListInfo {
    private Long appId;
    private List<Long> jobIdList;
}
