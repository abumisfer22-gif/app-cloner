# مستنسخ التطبيقات

**[تحميل التطبيق (APK)](https://github.com/abumisfer22-gif/app-cloner/raw/main/AppCloner.apk)**

ينشئ عدة نسخ مستقلة من أي تطبيق مثبّت (أندرويد 8 فأحدث): يغيّر معرّف التطبيق في
`AndroidManifest.xml` و`resources.arsc`، ثم يوقّع النسخة بمفتاح خاص بالهاتف ويثبّتها.

- `app/` التطبيق. المحرّك في `CloneEngine.java`، والتثبيت والتوقيع في `Cloner.java`.
- `sample/` تطبيق صغير للاختبار فقط.

البناء: `gradle :app:assembleRelease`. احتفظ بـ`release.jks` و`keystore.properties` ولا تنشرهما:
لا يمكن إصدار تحديث للتطبيق دونهما.
