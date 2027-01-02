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


### Verificação de duplicatas
Antes da conversão, o app usa um índice incremental da pasta de destino escolhida
e suas subpastas, procurando o formato desejado. Prioriza artista, artistas
participantes, artista do álbum, álbum, título e nome do arquivo. Duração e canais
reduzem os candidatos. Se não encontrar, verifica as pastas ainda não visitadas,
inclusive arquivos renomeados ou movidos dentro do destino escolhido. Cada pasta
é listada uma vez por lote e seus dados de áudio são reutilizados nas demais faixas.
Compara duração, assinatura dos
pacotes de áudio no mesmo formato e assinatura do áudio decodificado entre
formatos. Correspondências fortes aparecem como “Já existe no destino”, com o
caminho relativo. Nome, pasta e metadados não definem a correspondência.
A comparação decodificada atende faixas mono/estéreo de 5 segundos a 20 minutos;
arquivos ilegíveis ou comparações inconclusivas não comprovam duplicidade.
Tudo ocorre localmente. Nomes de destino ocupados são bloqueados antes da
codificação e conferidos novamente na exportação, mesmo se a assinatura for
inconclusiva. Faixas pendentes podem ser removidas da fila durante a conversão.
Pausar e retomar estão disponíveis no app e na notificação: a faixa atual é
concluída antes da pausa, evitando a exportação de arquivos incompletos.
Os originais são preservados por padrão. Na conversão para MP3, a limpeza
opcional exige confirmação a cada lote e só apaga FLAC originais selecionados
individualmente após correspondência de áudio completa, verificação de que os
dois documentos não mudaram e permissão de escrita. Nome igual não autoriza
exclusão. Se a validação ou a permissão falhar, o original é preservado.
A exclusão é permanente e MP3 não preserva toda a qualidade do FLAC.

**Conversão direta:** desative “Verificar duplicatas” para pular comparações de áudio.
Um índice temporário lista apenas os nomes na pasta escolhida e subpastas, uma
vez por lote, sem abrir as músicas existentes. Nomes iguais ou cópias numeradas
exibem uma escolha antes da codificação: substituir o arquivo de destino mostrado,
manter ambos (com nome numerado) ou cancelar somente aquela faixa. A substituição
exige suporte do provedor à renomeação segura e arquivo existente inalterado;
o arquivo antigo fica como backup até a nova exportação ser conferida.
A exclusão de originais não é permitida no modo direto. Esse modo não identifica
uma gravação cujo nome foi alterado além do sufixo numérico reconhecido.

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
