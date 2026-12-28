package tech.powerjob.common;

/**
 * OpenAPI 常量
 *
 * @author tjq
 * @since 2020/4/15
 */
public class OpenAPIConstant {

    private OpenAPIConstant(){

    }

    public static final String WEB_PATH = "/openApi";

    public static final String ASSERT = "/assert";

    public static final String AUTH_APP = "/authApp";

    /* ************* JOB 区 ************* */

    public static final String SAVE_JOB = "/saveJob";

    /***
     * @author wzt
     * @version 1.0.0
     * @description:
     * @params
     * @return
     * @time 2025/7/24 17:52
     */
    public static final String SAVE_JOB_LIST = "/saveJobList";
    public static final String COPY_JOB = "/copyJob";

    public static final String EXPORT_JOB = "/exportJob";

    /***
     * @author wzt
     * @version 1.0.0
     * @description:
     * @params
     * @return
     * @time 2025/7/24 17:52
     */
    public static final String EXPORT_JOB_LIST = "/exportJobList";
    public static final String FETCH_JOB = "/fetchJob";
    public static final String FETCH_ALL_JOB = "/fetchAllJob";
    public static final String QUERY_JOB = "/queryJob";
    public static final String DISABLE_JOB = "/disableJob";

    /***
     * @author wzt
     * @version 1.0.0
     * @description:
     * @params
     * @return
     * @time 2025/7/21 13:41
     */
    public static final String DISABLE_JOB_LIST = "/disableJobList";
    public static final String ENABLE_JOB = "/enableJob";
    public static final String DELETE_JOB = "/deleteJob";
    /***
     * @author wzt
     * @version 1.0.0
     * @description: 批量删除job
     * @params
     * @return
     * @time 2025/7/21 11:51
     */
    public static final String DELETE_JOB_LIST = "/deleteJobList";
    public static final String RUN_JOB = "/runJob";
    public static final String RUN_JOB2 = "/runJob2";
	

    /***
     * @author wzt
     * @version 1.0.0
     * @description:
     * @params
     * @return
     * @time 2025/7/21 14:05
     */
    public static final String RUN_JOB_LIST = "/runJobList";

    /***
     * @author wzt
     * @version 1.0.0
     * @description: 增加根据idList批量查询job接口
     * @params
     * @return
     * @time 2025/7/21 10:41
     */
    public static final String QUERY_JOB_BY_ID_LIST = "/queryJobByIdList";

    /***
     * @author wzt
     * @version 1.0.0
     * @description: 增加根据nameList批量查询job接口
     * @params
     * @return
     * @time 2025/11/20 11:47
     */
    public static final String QUERY_JOB_BY_NAME_LIST = "/queryJobByNameList";

    /* ************* Instance 区 ************* */

    public static final String STOP_INSTANCE = "/stopInstance";
    public static final String CANCEL_INSTANCE = "/cancelInstance";
    public static final String RETRY_INSTANCE = "/retryInstance";
    public static final String FETCH_INSTANCE_STATUS = "/fetchInstanceStatus";
    public static final String FETCH_INSTANCE_INFO = "/fetchInstanceInfo";
    public static final String QUERY_INSTANCE = "/queryInstance";
    

    /***
     * @author wzt
     * @version 1.0.0
     * @description:
     * @params
     * @return
     * @time 2025/7/21 14:29
     */
    public static final String RETRY_INSTANCE_LIST = "/retryInstanceList";
    public static final String QUERY_INSTANCE_LIST = "/queryInstanceList";

    /* ************* Workflow 区 ************* */

    public static final String SAVE_WORKFLOW = "/saveWorkflow";
    public static final String COPY_WORKFLOW = "/copyWorkflow";
    public static final String FETCH_WORKFLOW = "/fetchWorkflow";
    public static final String DISABLE_WORKFLOW = "/disableWorkflow";
    public static final String ENABLE_WORKFLOW = "/enableWorkflow";
    public static final String DELETE_WORKFLOW = "/deleteWorkflow";
    public static final String RUN_WORKFLOW = "/runWorkflow";
    public static final String SAVE_WORKFLOW_NODE = "/addWorkflowNode";

    /* ************* WorkflowInstance 区 ************* */

    public static final String STOP_WORKFLOW_INSTANCE = "/stopWfInstance";
    public static final String RETRY_WORKFLOW_INSTANCE = "/retryWfInstance";
    public static final String FETCH_WORKFLOW_INSTANCE_INFO = "/fetchWfInstanceInfo";
    public static final String MARK_WORKFLOW_NODE_AS_SUCCESS = "/markWorkflowNodeAsSuccess";

    /* ************* 鉴权 ************* */

    public static final String REQUEST_HEADER_ACCESS_TOKEN = "X-POWERJOB-ACCESS-TOKEN";

    public static final String REQUEST_HEADER_APP_ID = "X-POWERJOB-APP-ID";

    public static final String RESPONSE_HEADER_AUTH_STATUS = "X-POWERJOB-AUTH-PASSED";
}
