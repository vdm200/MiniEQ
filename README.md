# MiniEQ

Глобальный эквалайзер для Android 9+ (arm64): ядро на Rust, обработка через
системный эффект `DynamicsProcessing`, минималистичная Java-оболочка без
androidx/kotlin/Gradle.

- Полная документация: **[minieq/README.md](minieq/README.md)**
- Сборка APK: GitHub Actions workflow «Build MiniEQ.apk» (артефакт `MiniEQ`),
  либо локально:
  ```
  bash scripts/setup.sh     # JDK17 + Android SDK 35 + NDK r27c + Rust
  bash minieq/build.sh      # -> minieq/MiniEQ.apk
  ```

Возможности: глобальная обработка всех приложений, импорт пресетов Poweramp,
редактор своего параметрического пресета с живым применением, психоакустический
бас (тумблер + сила), лимитер, режим низкой задержки.