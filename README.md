> [!WARNING]
> 本项目的代码几乎全部由 AI 编写。开发者主要提供思路并组织 AI 进行工程化开发，无法完整审查所有代码。介意这一点的玩家和开发者请勿使用。

# Atelier

Atelier 让你在 Minecraft Java 版里用自然语言委托 AI 建造。你可以划出施工范围，引用另一处建筑作为参考，先看投影再决定是否施工。

## 安装

此分支适用于 **Minecraft 1.21.1** 和 Java 21。单人游戏安装在客户端。联机时，服务端和参与建造的客户端都要安装对应版本的模组。

使用 Fabric 时，将 Atelier、[Fabric API](https://modrinth.com/mod/fabric-api) 和 [Axiom](https://modrinth.com/mod/axiom) 放入 `mods` 目录。已验证的组合为 Fabric Loader 0.20.1、Fabric API 0.116.19+1.21.1，搭配 Axiom 6.2.0 或 6.2.1。

使用 NeoForge 时，安装同一份 Atelier JAR 和 Axiom。已验证的组合为 NeoForge 21.1.268、Sinytra Connector 2.0.0-beta.17+1.21.1、Forgified Fabric API 0.116.15+2.3.6+1.21.1，搭配 Axiom 6.2.0 或 6.2.1。

## 开始建造

在 Axiom 的建造工具中选择「Atelier 选区」，用左键拖出范围。按 `I` 管理选区。

按 `Y` 打开对话，在设置中连接 AI。你的委托和相关世界数据会发送给所选服务，可能消耗额度。建议先在测试世界体验。

在输入框中按 `Ctrl + I` 插入选区引用，说明要求后按回车发送。例如，引用两处选区后，告诉 AI 照着第一处的屋顶，在第二处建一间小屋。

选区授权需要单独确认。手动确认模式会先显示投影，自动确认模式会直接施工。施工时可以追加要求，也可以清空输入框后点击停工。

## 构建

用 JDK 25 运行 Gradle。在本机同时安装 JDK 21，供 Gradle 编译和测试。在本分支根目录执行 `./gradlew build`，Windows 使用 `.\gradlew.bat build`。构建会检查格式、运行单元测试并核验成品。安装包位于 `build/libs/`。

运行 `smokeServer` 和 `smokeClient` 可以检查服务端入口和单人建造流程。客户端测试需要图形环境。要验证专服与两名玩家的同步，请先运行 `preparePeers`。在确认接受 [Minecraft EULA](https://aka.ms/MinecraftEULA) 后，使用 Python 3.10 或更高版本执行 `python test/peers.py --accept-eula`。测试只在本机创建临时世界。
