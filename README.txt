FaceID Android app (WebView wrapper) - build the APK without installing anything

1. Create a free GitHub account, make a NEW repository (any name).
2. Upload ALL files of this folder to it (keep the folders, including the hidden
   .github folder). Easiest: on your computer run
      git init && git add -A && git commit -m init
      git branch -M main && git remote add origin <your repo url> && git push -u origin main
   or use GitHub Desktop.
3. Open the repo > Actions tab > "Build APK" runs automatically (about 3-5 minutes).
4. Open the finished run > Artifacts > FaceID-apk > download the zip > unzip > app-debug.apk
5. Send app-debug.apk to your phone, open it, allow "install unknown apps", install.
6. Open "Face ID", allow the camera.

Alternative: open this folder in Android Studio and press Build > Build APK(s).
