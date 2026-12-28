package tech.powerjob.common.model;

import lombok.Data;
import tech.powerjob.common.request.http.SaveJobInfoRequest;

import java.util.List;

/**
 * @author wangzitong
 * @version 1.0.0
 * @ClassName
 * @Description
 * @createTime 2025年07月24日 18:16:29
 */
@Data
public class SaveJobListInfo {
    private Long appId;
    private List<SaveJobInfoRequest> requestList;
}
