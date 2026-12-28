#!/bin/bash
export BUILD_ID=spring_boot_build_`date "+%s%3N"`
path="${BASH_SOURCE-$0}"
path="$(dirname "${path}")"
path="$(cd "${path}";pwd)"
base=${path}/..
BASE_PATH="$(cd "${base}";pwd)"
BASE_BIN=${BASE_PATH}/bin

APP_BOOT=powerjob-server-starter
FILE_CONF=${BASE_BIN}/${APP_BOOT}.service
FILE_TPL=${BASE_BIN}/${APP_BOOT}.service.tpl
BASEPATH=${BASE_PATH//\//\\/}
if [ -f ${FILE_TPL} ] ; then
	cp -vr ${BASE_BIN}/${APP_BOOT}.service.tpl ${BASE_BIN}/${APP_BOOT}.service
else 
	cp -vr ${BASE_BIN}/${APP_BOOT}.service ${BASE_BIN}/${APP_BOOT}.service.tpl
fi
sed -i "s/\/opt\/deploy\/hollimos-adapter-svc/$(echo ${BASEPATH})/g" ${FILE_CONF}
#sed -i "s#^Environment=BASE_PATH=.*#Environment=BASE_PATH=$(echo ${BASE_PATH})#g" ${FILE_CONF}
#mv ${FILE_CONF} /lib/systemd/system/${APP_BOOT}.service
cp -vr ${FILE_CONF} /lib/systemd/system/
chmod +x ${BASE_BIN}/*.sh
systemctl daemon-reload
systemctl enable ${APP_BOOT}
systemctl restart ${APP_BOOT}
sleep 5
systemctl status ${APP_BOOT}
