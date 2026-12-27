<div align="center">
<img src="../../artwork/launcher-icon.png" width="80" alt="Wavefold Converter">
<h1>Wavefold Converter</h1>
</div>

[English](../../README.md) · [Português (Brasil)](README.md)

Conversor de áudio Android independente do player Wavefold, sem conta,
conexão obrigatória ou acesso amplo aos arquivos do dispositivo.

## Prévia 1
- Seleção de várias faixas MP3 ou FLAC.
- Conversão MP3 para FLAC de 24 bits e FLAC para MP3 de até 320 kbps.
- Preserva tags compatíveis e capa incorporada, verificando antes de exportar.
- Pasta de destino escolhida pelo usuário, sem substituir arquivos originais.
- Progresso, resultados individuais, cancelamento e aparência clara/escura.

MP3 é um formato com perdas. Converter MP3 para FLAC não recupera os dados
já perdidos. Metadados específicos de um formato podem não ser compatíveis.
A prévia não garante execução em segundo plano após encerramento do processo.
Conversão real no Android e provedores de arquivos precisam de testes.

## Desenvolvimento
JDK 21, Android SDK 37 e Gradle Wrapper:

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
python3 native/converter/test-fixtures.py
```

Motor FFmpeg 8.0.4 + LAME 3.100, ARM64, ARMv7 e x86_64. Instruções de compilação
em [native/converter](../../native/converter/README.md). Código do Wavefold
reutilizado com licença GPLv3, créditos e avisos de terceiros preservados.
Desenvolvimento na branch `dev`; versões estáveis revisadas na `main`.
