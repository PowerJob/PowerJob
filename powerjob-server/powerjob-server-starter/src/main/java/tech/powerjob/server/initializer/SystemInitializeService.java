package tech.powerjob.server.initializer;

/**
 * 系统初始化服务
 *
 * @author tjq
 * @since 2024/2/15
 */
public interface SystemInitializeService {

    String GOAL_INIT_LOCK = "goal_init_system";
    String GOAL_INIT_ADMIN = "goal_init_admin";
    String GOAL_INIT_NAMESPACE = "goal_init_namespace";
    String GOAL_INIT_TEST_ENV = "goal_init_test_env";
    String GOAL_INIT_DEFAULT_APP = "goal_init_default_app";

    /**
     * 初始化超级管理员
     */
    void initAdmin();

    /**
     * 初始化 namespace
     */
    void initNamespace();

    /**
     * 初始化试用环境
     */
    void initTrialEnv();

    /**
     * 初始化默认应用 (powerjob-worker-defualt)
     */
    void initDefaultApp();
}
