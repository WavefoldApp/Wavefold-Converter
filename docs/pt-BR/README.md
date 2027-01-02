<div align="center">
<img src="../../artwork/launcher-icon.png" width="80" alt="Wavefold Converter">
<h1>Wavefold Converter</h1>
</div>

[English](../../README.md) · [Português (Brasil)](README.md)

Conversor de áudio Android independente do player Wavefold, sem conta,
conexão obrigatória ou acesso amplo aos arquivos do dispositivo.

## v0.10-beta.3 (desenvolvimento)
- Seleção de várias faixas MP3 ou FLAC.
- Conversão MP3 para FLAC de 24 bits e FLAC para MP3 de até 320 kbps.
- Preserva tags compatíveis e capa incorporada, verificando antes de exportar.
- Pasta de destino escolhida pelo usuário, sem substituir arquivos originais.
- Fila com capa incorporada, título, artista, progresso de cada faixa e distinção entre pendentes, concluídas e não convertidas.
- Conversão em segundo plano, iniciada pelo usuário e independente da tela. O serviço de primeiro plano exibe progresso e opção de cancelar na notificação, quando permitida.
- Interface própria Wavefold em Compose Foundation, navegação flutuante, progresso animado e modos claro, escuro e sistema.
- O progresso da fila é compartilhado com a notificação de conversão.
- Escolha e salve a pasta de destino mesmo antes de adicionar faixas. O destino opcional da biblioteca Wavefold usa a pasta local escolhida e organiza por artista do álbum/álbum, sem substituir os originais.
- Menor esforço de CPU na compressão FLAC sem perdas e leitura direta dos documentos locais quando suportada, sem reduzir intencionalmente a qualidade do áudio decodificado.

MP3 é um formato com perdas. Converter MP3 para FLAC não recupera os dados
já perdidos. Metadados específicos de um formato podem não ser compatíveis.
As conversões em andamento pertencem ao serviço, não à tela. Encerramento forçado, término do processo pelo sistema, reinicialização do aparelho ou limites do serviço em primeiro plano do Android podem interromper a fila; a retomada automática após término do processo não é garantida. Os arquivos concluídos permanecem. Conversão real, notificações e provedores de arquivos ainda precisam de testes em aparelhos físicos.

A tela Configurações → Sobre exibe a versão instalada e o link do projeto. Configurações → Atualizações consulta o GitHub oficial, pode notificar uma vez por versão e baixa arquivos somente quando você toca em Baixar. Verifica SHA-256, pacote, código de versão e certificado exclusivo do Converter antes de abrir o instalador Android. A consulta automática é desativável, com opção de incluir betas. A conversão permanece offline e nenhum áudio é enviado.


### Conversão direta e paralela
Por padrão, sem varredura ou comparação de músicas no destino. Uma fila SQLite temporária
e indexada organiza os trabalhos. De um a quatro conversores independentes,
conforme CPU, RAM, temperatura, economia de energia e espaço disponível.
A exportação é serializada e o provedor local do Android cria um nome livre
quando o solicitado já existe, sem sobrescrever arquivos. Ative “Ignorar arquivos
existentes” para indexar somente os nomes na pasta e subpastas com SQLite e
pular automaticamente nomes iguais ou cópias numeradas, quando possível antes
da conversão. Nome não comprova identidade de áudio; a primeira listagem pode
demorar em bibliotecas grandes. A pausa aguarda as
conversões em andamento. Não convertidas podem ser recolhidas e removidas
da fila individualmente ou juntas ao final do lote. A seção distingue nome
existente, mesmo formato e falhas. A exclusão dos arquivos originais não
convertidos é separada e exige confirmação explícita de exclusão permanente.

Por padrão, os originais são mantidos. A exclusão opcional e confirmada de
FLAC exige um MP3 recém-convertido e validado, com bytes iguais ao MP3 preparado,
permissão de escrita e identificação inalterada dos documentos. A opção manual
também está disponível individualmente ou em lote nas faixas convertidas na fila atual. Se não for possível
confirmar a segurança da exclusão, o FLAC é preservado. Nenhum arquivo existente
em outra pasta é usado como motivo para apagar automaticamente o original. MP3 tem perdas.

## Desenvolvimento
JDK 21, Android SDK 37 e Gradle Wrapper:

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease
python3 -m unittest discover -s .github/scripts -p 'test_*.py'
python3 native/converter/test-fixtures.py
```

Motor FFmpeg 8.0.4 + LAME 3.100, ARM64, ARMv7 e x86_64. Instruções de compilação
em [native/converter](../../native/converter/README.md). Código do Wavefold
reutilizado com licença GPLv3, créditos e avisos de terceiros preservados.
Desenvolvimento na branch `dev`; versões estáveis revisadas na `main`. Consulte [CI, Dependabot e configuração de releases](RELEASES.md).
