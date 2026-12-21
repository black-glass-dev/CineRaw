# CineRaw — প্রকল্প পরিকল্পনা (PLAN)

> **সংক্ষেপে:** অ্যান্ড্রয়েডের জন্য একটি প্রো-স্টাইল RAW ক্যামেরা অ্যাপ। পূর্ণ ম্যানুয়াল কন্ট্রোল,
> সকল ধরনের গ্রিড ওভারলে, DNG (RAW) সেভ। যত বেশি সম্ভব কোর লজিক C++ (NDK) — অপটিমাইজড, NEON SIMD।
> APK তৈরি হবে GitHub Actions দিয়ে, পাবলিক **Releases** সেকশনে যাবে।

---

## ১. গবেষণার ফলাফল (২১ ডিসেম্বর ২০২৬ অবধি)

### ক) RAW ক্যাপচার (Android Camera2)
- **RAW পাইপলাইন:** `ImageFormat.RAW_SENSOR` ImageReader → `android.hardware.camera2.DngCreator` দিয়ে DNG ফাইল লেখা। ক্লাসটি API 21+ থেকে আছে; `setThumbnail(Bitmap)` (সর্বোচ্চ **256px**), `setOrientation`, `setDescription` সাপোর্ট করে।
- **সেরা DNG-র জন্য:** `STATISTICS_LENS_SHADING_MAP_MODE_ON` চালু করতে হয় (যদি `LENS_SHADING_CORRECTION_AVAILABLE` হয়) — তাহলে DNG-তে লেন্স শেডিং ম্যাপ, কালার ম্যাট্রিক্স ও নয়েজ মডেল বসে যায়, যা Lightroom/RawTherapee-তে সঠিক ডেভেলপমেন্ট দেয়।
- RAW সাপোর্ট যাচাই: `REQUEST_AVAILABLE_CAPABILITIES`-এ `REQUEST_AVAILABLE_CAPABILITIES_RAW` থাকা লাগবে; সাইজ `SCALER_STREAM_CONFIGURATION_MAP.getOutputSizes(RAW_SENSOR)` থেকে।
- স্টিল ক্যাপচারে একসাথে RAW + JPEG টার্গেট দোটাই দেওয়া যায় (একটি CaptureRequest-এ দুই ImageReader)। আমরা ৩টি স্ট্রিম (preview + RAW + JPEG) নিয়ে শুরু করব, ডিভাইস রিজেক্ট করলে ফলব্যাক চেইন চালাব (নিচে আর্কিটেকচার)।

### খ) ম্যানুয়াল কন্ট্রোল (Camera2 keys)
| কন্ট্রোল | কী | শর্ত |
|---|---|---|
| ISO | `SENSOR_SENSITIVITY` (রেঞ্জ `SENSOR_INFO_SENSITIVITY_RANGE`) | `CONTROL_AE_MODE=OFF` |
| শাটার স্পিড | `SENSOR_EXPOSURE_TIME` (রেঞ্জ `SENSOR_INFO_EXPOSURE_TIME_RANGE`) + `SENSOR_FRAME_DURATION` | একইসাথে একই `AE_MODE=OFF` |
| EV কম্পেনসেশন | `CONTROL_AE_EXPOSURE_COMPENSATION` + `CONTROL_AE_COMPENSATION_STEP` | শুধু অটো-AE চলাকালীন |
| হোয়াইট ব্যালান্স | `CONTROL_AWB_MODE=OFF` + `COLOR_CORRECTION_MODE=TRANSFORM_MATRIX` + `COLOR_CORRECTION_GAINS {R,Gb,Gr,B}` | Kelvin → RGB gains রূপান্তর আমাদের C++-তে |
| ফোকাস | `CONTROL_AF_MODE=OFF` + `LENS_FOCUS_DISTANCE` (মিন ফোকাস ডিস্ট্যান্স `LENS_INFO_MINIMUM_FOCUS_DISTANCE` থেকে) | অটো ফোকাসে `AF_MODE=AUTO` + ট্যাপ-টু-ফোকাস (`AF_REGIONS`, `AF_TRIGGER`) |
| জুম | `SCALER_CROP_REGION` (active array-এর কেন্দ্র ঘিরে crop) | pinch + স্লাইডার |
| টর্চ | `FLASH_MODE_TORCH` | `FLASH_INFO_AVAILABLE` |
- ম্যানুয়াল এক্সপোজার চালু থাকলে শাটার/ISO-র যেটা দেওয়া হয়নি সেটা আগের মিটারড মান দিয়ে ধরে রাখা হবে (tv/priority-এর মতো আচরণ)।
- প্রতিটি প্রিভিউ ফ্রেমের `CaptureResult` থেকে HUD আপডেট: ISO · shutter · EV · focus · zoom · AF/AE state।

### গ) গ্রিড ওভারলে (যা যা থাকবে)
1. অফ ২. Rule of Thirds (৩×৩) ৩. Fourths (৪×৪) ৪. Golden Ratio (φ: ০.৩৮২/০.৬১৮) ৫. Diagonals (মূল ডায়াগোনাল + কর্নার ৪৫° লাইন) ৬. Center Cross
+ আলাদা **ফ্রেম গাইড**: ১:১, ৩:২, ৪:৩, ১৬:৯, ২১:৯ (সেন্টার-ক্রপ রেক্ট্যাঙ্গল)।

### ঘ) রেফারেন্স অ্যাপ (ওপেন সোর্স) যা থেকে ফিচার আইডিয়া নেওয়া
- **Open Camera** (GPLv3): Camera2 manual ISO/shutter/WB/focus, RAW (DNG), বিভিন্ন গ্রিড + crop guide, histogram, focus peaking, zebra।
- **Photon Camera**: রিয়েল-টাইম histogram, focus peaking, ম্যানুয়াল ডায়াল UI।
- আমাদের v0.1-এ: গ্রিডসমূহ + ফ্রেম গাইড + histogram + focus peaking + সম্পূর্ণ ম্যানুয়াল কন্ট্রোল।

### ঙ) টুলচেইন (সর্বশেষ স্থিতিশীল সংস্করণ, ডিসেম্বর ২০২৬)
| বস্তু | সংস্করণ | নোট |
|---|---|---|
| Android Gradle Plugin | **9.5.0** (অক্টোবর ২০২৬) | নতুন DSL; **built-in Kotlin** — আলাদা kotlin-android প্লাগিন বাদ (সাথে বান্ধবী নয়) |
| Gradle | **9.6.0** | AGP 9.5-এর ন্যূনতম/ডিফল্ট |
| NDK | **r30 = 30.0.16248370** (LTS, সেপ্টেম্বর ২০২৬) | clang 21, libc++; ১৬KB পেজ অ্যালাইন ডিফল্ট |
| CMake | **3.31.5** (SDK-র প্যাকেজ) | |
| compileSdk / targetSdk | **36** (Android 16) | Play Store বাধ্যতামূলক টার্গেট |
| minSdk | **24** (Android 7.0) | DNG/RAW-এর ব্যবহারিক সীমা |
| C++ | **C++23** (`CMAKE_CXX_STANDARD 23`) | NDK r30-এর libc++ সমর্থিত |
| JDK (CI) | 17 | AGP 9 ন্যূনতম ১৭ |

---

## ২. v০.১ — এই ব্যাচে যা তৈরি হচ্ছে (বেসিক অ্যাপ)

### ক) ফিচার তালিকা
1. **প্রিভিউ**: TextureView, পূর্ণ-স্ক্রিন center-cover স্কেলিং, সবুজ রিটিকেলসহ ট্যাপ-টু-ফোকাস/মিটারিং।
2. **ম্যানুয়াল কন্ট্রোল প্যানেল** (৬টি স্লাইডার, প্রতিটিতে AUTO পজিশন):
   `ISO` · `SPEED (শাটার)` · `EV` · `FOCUS (ম্যানুয়াল ডিস্ট্যান্স)` · `WB (Kelvin)` · `ZOOM (১×–৮×)`
3. **ক্যাপচার ফরম্যাট** (সেটিংসে): RAW+JPEG / RAW only / JPEG only → DNG (`image/x-adobe-dng`) + JPEG, DCIM/CineRaw-এ।
4. **গ্রিড + ফ্রেম গাইড** (উপরের তালিকা অনুযায়ী), কুইক-সাইকল বাটন।
5. **হিস্টোগ্রাম** (RGB + লুমা) — প্রিভিউ ফ্রেম থেকে, C++-এ গণনা, ~১০ fps।
6. **ফোকাস পিকিং** — C++ Sobel গ্রেডিয়েন্ট + NEON, ARGB ওভারলে।
7. **টর্চ, ক্যামেরা সুইচ (পিছন/সামনে), টাইমার (২/৫/১০s), শাটার বাটন + লাস্ট-শট থাম্বনেইল।**
8. **সেটিংস স্ক্রিন**: ফরম্যাট, গ্রিড, গাইড, হিস্টোগ্রাম, পিকিং, টাইমার (SharedPreferences)।
9. **HUD**: চলমান ISO/shutter/EV/focus/zoom/AF-state রিডআউট।

### খ) আর্কিটেকচার — কোথায় C++, কোথায় Kotlin
```
app/src/main/cpp/            ← সম্পূর্ণ নতুন ইমেজ-কোর (C++23, -O3, NEON)
├── jni_bridge.cpp           ← JNI এন্ট্রি (static naming, R8-keep সহ)
├── core/histogram.cpp       ← YUV→RGB কনভার্ট (NEON) + 4×256 হিস্টোগ্রাম
├── core/focus_peaking.cpp   ← Sobel ম্যাগনিটিউড (NEON u8 অ্যারিথমেটিক) → ARGB মাস্ক
├── core/wb_kelvin.cpp       ← Kelvin → RGB gains (প্রিসিশন কালার সায়েন্স)
└── core/raw_thumbnail.cpp   ← Bayer ব্লক-অ্যাভারেজ বাইনিং + গামা → DNG থাম্বনেইল (৪ থ্রেড)

app/src/main/java/...        ← ক্যামেরা গ্লু (Camera2 একটি Java/Kotlin API, তাই পাতলা লেয়ার)
├── camera/CameraController  ← সেশন, রিকোয়েস্ট বিল্ডার, ৩A ম্যানুয়াল কী, ফলব্যাক চেইন
├── camera/Capabilities      ← সব রেঞ্জ/সাইজ/সাপোর্ট একবার পড়ে সংরক্ষণ
├── raw/RawSaver             ← DngCreator + MediaStore (Q+ / legacy দুই পথ)
├── ui/GridView, HistogramView, FocusPeaking(ImageView), ControlSlider
└── MainActivity, SettingsActivity, SettingsRepository, NativeBridge
```
**নীতি:** যেকোনো পিক্সেল-সংক্রান্ত/গণনামূলক কাজ = C++। ক্যামেরা স্টেট মেশিন ও UI = Kotlin (Camera2 API নিজেই JVM-এ)।

### গ) মূল ডিজাইন সিদ্ধান্ত
- **সেশন ফলব্যাক চেইন:** `[preview+RAW+JPEG+analysis] → [preview+RAW+JPEG] → [preview+RAW] → [preview+JPEG] → [preview]`
  (ডিভাইস ৪ স্ট্রিম সাপোর্ট না করলেও অ্যাপ কাজ করবে; analysis = হিস্টোগ্রাম/পিকিং স্ট্রিম)।
- **ম্যানুয়াল স্লাইডার = ইনডেক্স ভিত্তিক**, ০ নম্বর প্রগ্রেস = AUTO। ডিভাইসের আসল রেঞ্জ থেকেই ISO/shutter স্টেপ তৈরি হয়।
- **থ্রটলিং:** স্লাইডার ড্র্যাগে ৮০ms coalescing; হিস্টোগ্রাম ≥১০০ms, পিকিং ≥৬৬ms গ্যাপ।
- **থ্রেড:** camera থ্রেড (সব Camera2 callback), image থ্রেড (ImageReader), ioExecutor (DNG/JPEG লেখা), main (UI)।
- **ফরম্যাট বদল = সেশন রিবিল্ড** (স্ট্রিম সেট বদলায়)।

---

## ৩. পরবর্তী পর্যায় (পরবর্তী নির্দেশনায় / স্বয়ংক্রিয়ভাবে)

### v০.২ — অপটিমাইজেশন ব্যাচ
- NEON কভারেজ বাড়ানো, LTO/ThinLTO, R8 keep-rule শুদ্ধিকরণ, APK সাইজ কাটা
- স্টার্টআপ টাইম, প্রিভিউ ফার্স্ট-ফ্রেম লেটেন্সি, ক্যাপচার ল্যাটেন্সি মাপা ও কমানো
- ফ্রেম-ড্রপ মনিটরিং, মেমরি পুল (RAW বাফার রিইউজ)

### v০.৩ — অ্যাডভান্সড ফিচার (সম্ভাব্য)
জিওট্যাগ, লেভেল/হরাইজন, zebra stripes, এক্সপোজার ব্র্যাকেটিং, বার্স্ট, শাটার-টাইমার সাউন্ড,
লগ/10-bit প্রিভিউ, ফোকাস পিকিং কালার-চয়ন, ভিডিও (পরে)।

---

## ৪. কাজের ধরন (যাতে বারবার নির্দেশনা না দিতে হয়)

1. **আমিই পুরো ব্যাচ একসাথে কাজ করি** — প্রতিটি ধাপে জিজ্ঞেস করব না; যুক্তিসংগত সিদ্ধান্ত নিয়ে এগোই।
2. আপনি শুধু **দুটি জিনিস** দেন: (ক) নির্দেশনা/ফিচার-আইডিয়া, (খ) ডিভাইসে টেস্ট ফিডব্যাক।
3. প্রতিটি ব্যাচ শেষে আমি: (ক) CI দিয়ে বিল্ড যাচাই করব, (খ) সংক্ষিপ্ত বাংলা রিপোর্ট দেব।
4. ভুল ধরা পড়লে সাথে সাথে ঠিক করব — আপনাকে জানাতে হবে শুধু তখনই যখন আপনার সিদ্ধান্দ লাগবে।

## ৫. APK বিতরণ (GitHub Actions → Releases)
- ওয়ার্কফ্লো: `.github/workflows/release-apk.yml`
  - **ট্রিগার:** `workflow_dispatch` (আমি চালাব) অথবা `v*` ট্যাগ পুশ।
  - JDK 17 + Android SDK + NDK r30 ইনস্টল → `./gradlew assembleRelease` → স্বাক্ষরিত APK →
    **Releases** সেকশনে (`latest` ট্যাগ-এ সবসময় আপডেট, ট্যাগ হলে ভার্সনড রিলিজ)।
- স্বাক্ষরের কীওশন রিপোরিটির **secret**-এ আছে; লোকালে না থাকলে debug স্বাক্ষর দিয়ে বিল্ড হয় (ইনস্টলযোগ্য)।
- আইকন: আপনি বানাবেন → `res/mipmap-*/ic_launcher.png` ও `mipmap-anydpi-v26/ic_launcher.xml`-এ বসানো হবে
  (এখন placeholder আছে)।

## ৬. টেস্টিং বণ্টন
| কে | কী |
|---|---|
| আমি | প্রতি ব্যাচে GitHub Actions দিয়ে বিল্ড+স্বাক্ষর যাচাই; স্ট্যাটিক রিভিউ; লোকালে যতটুকু সম্ভব |
| আপনি | প্রকৃত ডিভাইসে ইনস্টল করে ফিচার টেস্ট → ফিডব্যাক দেবেন |

## ৭. ঝুঁকি ও সীমাবদ্ধতা (সৎভাবে)
- প্রতিটি ডিভাইসের HAL আচরণ আলাদা (RAW সাইজ, স্ট্রিম কম্বিনেশন, ম্যানুয়াল কী সাপোর্ট) —
  তাই ফলব্যাক চেইন ও রেঞ্জ-শুধুকরণ দিয়ে নিরাপদ রাখা হয়েছে; টেস্টে কোনো ডিভাইসে সমস্যা জানালে সাথে সাথে ঠিক করা হবে।
- v0.১ পোর্ট্রেট-লক (রোটেশন পরে যোগ হবে); ভিডিও নেই; জিওট্যাগ নেই।
