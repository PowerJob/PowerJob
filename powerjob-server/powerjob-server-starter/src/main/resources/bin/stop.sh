#!/bin/bash
export BUILD_ID=powerjob_`date "+%s%3N"`
path="${BASH_SOURCE-$0}"
path="$(dirname "${path}")"
path="$(cd "${path}";pwd)"
base=${path}/..
BASE_PATH="$(cd "${base}";pwd)"
BASE_BIN=${BASE_PATH}/bin

APP_BOOT=powerjob-server-starter

case "`uname`" in
    Linux)
		linux=true
		;;
	*)
		linux=false
		;;
esac

function localIP() {
    case "`uname -v`" in
        *Darwin*)
         server_ip=`echo "show State:/Network/Global/IPv4" | scutil | grep PrimaryInterface | awk '{print $3}' | xargs ifconfig | grep inet | grep -v inet6 | awk '{print $2}'`
         ;;
        *Ubuntu*)
        server_ip=`ip addr|grep inet|grep -v inet6|grep -E 'ens|eno|vbr0|enp|enx|eth|em|wl|ww'|awk '{print $2}'|cut -f1 -d '/'|head -1`
        ;;
        *)
        server_ip=`ip addr|grep inet|grep -v inet6|grep -E 'ens|eno|vbr0|enp|enx|eth|em|wl|ww'|awk '{print $2}'|cut -f1 -d '/'|head -1`
         ;;
    esac
    echo ${server_ip}
}

function optf(){
	eval A='('$*')'
	for i in ${!A[*]}
	do
		OPT=${A[$i]}
		if [[ $OPT == -D* ]];then
			JAVA_OPTS=" $JAVA_OPTS $OPT"
			unset A[$i]
		fi
	done
	echo ${JAVA_OPTS}
}

function heapf(){
	eval A='('$*')'
	for i in ${!A[*]}
	do
		OPT=${A[$i]}
		if [[ $OPT == -X* ]];then
			JAVA_HEAP_OPTS=" $JAVA_HEAP_OPTS $OPT"
			unset A[$i]
		fi
	done
	echo ${JAVA_HEAP_OPTS}
}

function active(){
	eval A='('$*')'
	for i in ${!A[*]}
	do
		OPT=${A[$i]}
		if [[ $OPT == -Dspring.profiles.active* ]];then
			ENV_ACTIVE=${OPT##*=}
		fi
	done
	echo ${ENV_ACTIVE}
}

CONF=${BASE_BIN}/config/application.properties
ENV_ACTIVE=`active $*`
if [ -n "${ENV_ACTIVE}" ] ; then
	echo "ENV:${ENV_ACTIVE}"
	sed -i "s#^spring.profiles.active=.*#spring.profiles.active=$(echo ${ENV_ACTIVE})#g" $CONF
fi

LOG_CONF=${BASE_BIN}/logback-product.xml
ENV_NAME=`sed '/spring.profiles.active/!d;s/.*=//' $CONF | tr -d '\r'`
echo "ENV_ACTIVE:${ENV_NAME}"
APP_NAME=${APP_BOOT}-${ENV_NAME//,/_}
HTTP_PORT=`sed '/^server.port/!d;s/server.port=//' $CONF | tr -d '\r'`
SERVER_IP=`localIP`

ACTIVE_CONF=${BASE_BIN}/config/application-${ENV_NAME}.properties
if [ -f ${ACTIVE_CONF} ] ; then
	PORT=`sed '/^server.port/!d;s/server.port=//' $ACTIVE_CONF | tr -d '\r'`;
	if [ -n "$PORT" ] ; then
		HTTP_PORT=$PORT;
	fi;
fi
echo "SERVER_IP:${SERVER_IP},HTTP_PORT:${HTTP_PORT}"

if [ -n "${APP_NAME}" ] ; then
	kid=`ps -ef |grep ${APP_NAME}|grep -v grep|awk '{print $2}'`
	echo "[${SERVER_IP}]pid[$kid] from `uname` system process!"
fi

echo ==============================================================
echo PATH: ${BASE_PATH}
echo APP: ${APP_BOOT}
echo PID: ${kid}
echo ARCH: `uname -m`
echo OS: `sed '/PRETTY_NAME/!d;s/.*=//' /etc/os-release`
echo ==============================================================

if [ -n "${kid}" ]; 
then
	echo "${APP_NAME} pid:${kid}"
	kill -9 ${kid}
	DEV_LOOPS=0;
	while(true);
	do
		sleep 5;
		if $linux; then
			kpid=`ps -ef|grep java|grep "${APP_NAME}"|grep -v grep|awk '{print $2}'`
		else 
			kpid=`ps -ef|grep java|grep "${APP_NAME}"|grep -v grep|awk '{print $2}'`
		fi
		
		if [ "${kpid}" != "" ] ; then
			kill -9 ${kpid}
		else
		    echo ----------------------------${app_name} STOPED SUCCESS------------------------------------
			break;
		fi
		
		if [ ${DEV_LOOPS} -gt 10 ] ; then
			echo "${APP_NAME}[${kpid}] STOPED FAIL [ ${DEV_LOOPS} times ]!"
			break;
		else
			let DEV_LOOPS=${DEV_LOOPS}+1;
			printf "...";
		fi
	done;
else
	echo "${APP_NAME} pid isn't exist or has STOPED !"
fi
