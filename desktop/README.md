# Planner Pro para Windows

Depois de gerar o pacote conforme a seção Empacotamento, abra `dist/PlannerPro/PlannerPro.exe` com duplo clique. Na versão portátil, mantenha a pasta `PlannerPro` inteira junta. A interface é feita em Python com PySide6 e inicia automaticamente a API local em Java com Spring Boot. O pacote inclui os dois ambientes de execução.

## Dados

- O banco fica em `%LOCALAPPDATA%\PlannerPro\planner.sqlite3`.
- Use **Importar dados** para abrir um JSON exportado da sua instalação do Planner web. Reimportar o mesmo arquivo é seguro.
- As horas extras do Planner web aparecem na seção própria da tela de ponto. Os registros antigos têm data, saída e duração extra. Novos turnos também guardam a entrada, a saída prevista e o tempo total trabalhado.
- **Fazer backup** grava uma cópia SQLite em `%LOCALAPPDATA%\PlannerPro\backups`. Para restaurar manualmente, feche o aplicativo, mova o banco atual e os arquivos `planner.sqlite3-wal` e `planner.sqlite3-shm` (se existirem) para uma pasta de reserva, e copie o backup para a pasta original com o nome `planner.sqlite3`.

## Pausa e horas extras

Antes de iniciar o turno, configure a pausa prevista. O valor inicial é 60 minutos e a opção **Sem pausa** corresponde a zero. Use **Pausar** e **Retomar** quantas vezes precisar. Se fechar o aplicativo durante uma pausa, o registro continua e pode ser retomado ao reabrir.

O cálculo soma o tempo trabalhado após a saída prevista e a parte da pausa prevista efetivamente trabalhada dentro do expediente, depois de completar a carga prevista. Em um turno das 15h às 22h com 60 minutos de pausa prevista, trabalhar o turno inteiro sem pausa gera uma hora extra. Fazer 30 minutos de pausa gera 30 minutos extras no mesmo cenário. O histórico e o CSV registram a duração total das pausas.

## Detalhes do histórico de ponto

Em **Ponto**, dê dois cliques em um registro ou selecione uma linha e clique em **Abrir detalhes**. Os turnos do aplicativo mostram os horários e intervalos registrados. As horas extras importadas mostram a data, a saída e a duração disponíveis no registro original.

Use **Salvar observação** para guardar um comentário que também aparece no CSV. **Excluir hora extra** pede confirmação. Nos turnos do aplicativo, o comando remove a hora extra do histórico e do CSV e preserva a entrada, a saída e as pausas. Nos registros importados, o lançamento de hora extra sai da lista e do CSV.

## Desenvolvimento

Use Python 3.13, JDK 21 ou superior e Maven. A partir da pasta `desktop`:

```powershell
python -m pip install -r frontend/requirements.txt
mvn.cmd -f backend/pom.xml package
python frontend/main.py
```

Use `python frontend/main.py --data-dir CAMINHO` para executar com um banco de teste separado.

## Empacotamento

```powershell
python -m pip install -r frontend/requirements.txt "PyInstaller>=6.12,<7"
.\build.ps1 -JavaHome "C:\caminho\do\jdk"
```

Com o Planner fechado, o build roda os testes Java, prepara o pacote com PyInstaller e `jlink` e publica em `dist/PlannerPro`. Para gerar também `dist/PlannerPro-Setup.exe`, passe `-InstallerCompiler` com o caminho do `ISCC.exe` do Inno Setup.
