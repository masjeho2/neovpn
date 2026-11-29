#!/bin/sh
# Jalankan dari folder proyek:  cd ~/neovpn && unzip -o ~/neovpn-fixes.zip && sh apply.sh
set -e
rm -f app/src/main/java/com/neovpn/service/Tun2SocksService.kt   # kode mati
sed -i '/bumptech.glide/d' app/build.gradle.kts                    # Glide tidak dipakai
rm -f pm2-app.js pm2-apkneovpn.config.js pm2-config.json .htaccess # config lama yang saling bertabrakan
echo "OK. Android: ./gradlew assembleArmRelease"
echo "Web   : pm2 delete apkneovpn; pm2 start ecosystem.config.js; pm2 save"
