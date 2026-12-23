@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun MainScreen(
    channels: List<LiveChannelInfo>,
    mixChannelIds: List<Long> = emptyList(),
    tvInputs: List<TvInputItem> = emptyList(),
    apps: List<TvAppInfo>,
    currentBgUri: String?,
    showRecommendations: Boolean,
    isRecommendationsLoading: Boolean = false,
    isOverlay: Boolean = false,
    onOpenSettings: () -> Unit,
    onAppClick: (String) -> Unit,
    onProgramClick: (Uri?) -> Unit,
    games: List<TvAppInfo> = emptyList(),
    maxAppsPerRow: Int = 10,
    sectionOrder: List<String> = listOf("recommendations", "favorites", "apps", "inputs", "games"),
    inputSwitchSoundEnabled: Boolean = false,
    favoritePackages: Set<String> = emptySet(),
    favoriteCustomOrder: List<String> = emptyList(),
    onToggleFavorite: (String) -> Unit = {},
    onMoveApp: (
        packageName: String,
        direction: Int,
        isGame: Boolean,
        originSection: String
    ) -> Unit = { _, _, _, _ -> },
    providerGroups: List<ChannelProviderGroup> = emptyList()
) {

    val focusManager = LocalFocusManager.current
    val context = LocalContext.current
    val hostView = LocalView.current

    var tickSoundId by remember { mutableIntStateOf(0) }
    var tickSoundLoaded by remember { mutableStateOf(false) }
    var sourceSwitchSoundId by remember { mutableIntStateOf(0) }
    var sourceSwitchSoundLoaded by remember { mutableStateOf(false) }
    var lastNavigationSoundTime by remember {
        mutableLongStateOf(0L)
    }

    val navigationSoundPool = remember(context) {
        SoundPool.Builder()
            .setMaxStreams(2)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .build()
    }

    DisposableEffect(navigationSoundPool) {
        navigationSoundPool.setOnLoadCompleteListener { _, sampleId, status ->
            val loaded = status == 0

            when (sampleId) {
                tickSoundId -> tickSoundLoaded = loaded
                sourceSwitchSoundId -> sourceSwitchSoundLoaded = loaded
            }

            Log.d(
                "LauncherSound",
                "Загрузка: sampleId=$sampleId, status=$status"
            )
        }

        tickSoundId = navigationSoundPool.load(
            context,
            R.raw.effect_tick_48k,
            1
        )

        // Звук переключения входа загружается один раз, а не при каждом переключении.
        sourceSwitchSoundId = navigationSoundPool.load(
            context,
            R.raw.xboxone,
            1
        )

        onDispose {
            navigationSoundPool.setOnLoadCompleteListener(null)
            navigationSoundPool.release()
        }
    }

    // playSoundEffect() is gated by the host View's sound-effects flag.
    // Enable it for this launcher surface; Android's global system-sounds setting
    // can still mute framework effects. Выполняется один раз, а не при каждой рекомпозиции.
    LaunchedEffect(hostView) {
        hostView.isSoundEffectsEnabled = true
    }

    var selectedAppForMenu by remember { mutableStateOf<TvAppInfo?>(null) }
    var selectedAppIsGame by remember { mutableStateOf(false) }
    var selectedAppOriginSection by remember { mutableStateOf("apps") }
    var favoriteFocusRestorePackage by remember { mutableStateOf<String?>(null) }
    var favoriteFocusRestoreSection by remember { mutableStateOf<String?>(null) }
    var moveModePackage by remember { mutableStateOf<String?>(null) }
    var moveModeIsGame by remember { mutableStateOf(false) }
    var moveModeOriginSection by remember { mutableStateOf<String?>(null) }
    // Lock the exact rendered whole-screen translation when entering move mode.
    // Focus may change rows while the item is reordered, but the screen must not follow it.
    var moveModeLockedContentOffsetPx by remember { mutableFloatStateOf(0f) }
    var moveModeStartFocusedRowIndex by remember { mutableIntStateOf(0) }
    var moveModeLockedSectionOffsets by remember { mutableStateOf<Map<String, Dp>?>(null) }
    var moveModeLockedBackgroundOffsetPx by remember { mutableFloatStateOf(Float.NaN) }
    var moveModeConsumedKeyUp by remember { mutableIntStateOf(KeyEvent.KEYCODE_UNKNOWN) }
    var focusedRowIndex by remember { mutableIntStateOf(0) }
    var focusedAppColumnIndex by remember { mutableIntStateOf(0) }
    // Each section remembers its own selection; never derive the target card
    // from the column/index of the section we're leaving.
    var lastFocusedAppsRowOffset by remember { mutableIntStateOf(0) }
    var lastFocusedAppsColumn by remember { mutableIntStateOf(0) }
    var lastFocusedFavoriteIndex by remember { mutableIntStateOf(0) }
    var lastFocusedInputIndex by remember { mutableIntStateOf(0) }
    var lastFocusedGameIndex by remember { mutableIntStateOf(0) }
    var focusedProviderPackage by remember {
        mutableStateOf<String?>(null)
    }

    var lastFocusedProviderIndices by remember {
        mutableStateOf<Map<String, Int>>(emptyMap())
    }
    var activeRowTitle by remember { mutableStateOf<String?>(null) }
    // Use an immediate content shift when focus moves between wrapped app rows,
    // so the newly focused card is already on the fixed focus line.

    val recommendationsListState = rememberLazyListState()
    val favoritesHorizontalScrollState = rememberScrollState()
    val appsHorizontalListState = rememberLazyListState()
    val inputsListState = rememberLazyListState()
    val gamesListState = rememberLazyListState()
    val providerRowHeight = 130.dp
    val providerRowGap = 18.dp

    var isFastScrolling by remember { mutableStateOf(false) }
    var leftRightPressStartTime by remember { mutableLongStateOf(0L) }
    var lastHorizontalDownTime by remember { mutableLongStateOf(0L) }
    var isHoldingLeftRight by remember { mutableStateOf(false) }
    var fastScrollResetJob by remember { mutableStateOf<Job?>(null) }
    val inputScope = rememberCoroutineScope()

    val normalizedMaxAppsPerRow = maxAppsPerRow.coerceIn(4, 50)
    val appRows = remember(apps, normalizedMaxAppsPerRow) {
        val chunks = apps.chunked(normalizedMaxAppsPerRow)
        if (chunks.isEmpty()) listOf(emptyList<TvAppInfo>()) else chunks
    }
    // A real Favorites row, separate from the complete Apps and Games sections.
    // Favorite games are included too; the original Apps/Games rows remain intact.
    val favoriteRowApps = remember(apps, games, favoritePackages, favoriteCustomOrder) {
        orderFavoriteApps(
            apps = (apps + games).distinctBy { it.packageName },
            favoritePackages = favoritePackages,
            favoriteCustomOrder = favoriteCustomOrder
        )
    }
    val hasFavoritesSection = favoriteRowApps.isNotEmpty()
    val hasInputsSection = tvInputs.isNotEmpty()

    val visibleSectionOrder = remember(
        sectionOrder,
        showRecommendations,
        hasFavoritesSection,
        hasInputsSection,
        games
    ) {
        sectionOrder.filter { sectionKey ->
            when (sectionKey) {
                "recommendations" -> showRecommendations
                "favorites" -> hasFavoritesSection
                "apps" -> true
                "inputs" -> hasInputsSection
                "games" -> games.isNotEmpty()
                else -> false
            }
        }.let { ordered -> if ("apps" in ordered) ordered else listOf("apps") }
    }
    val layoutSectionOrder = remember(
        sectionOrder,
        hasFavoritesSection,
        hasInputsSection,
        games
    ) {
        sectionOrder.filter { sectionKey ->
            when (sectionKey) {
                "recommendations" -> true
                "favorites" -> hasFavoritesSection
                "apps" -> true
                "inputs" -> hasInputsSection
                "games" -> games.isNotEmpty()
                else -> false
            }
        }.let { ordered ->
            if ("apps" in ordered) ordered else listOf("apps")
        }
    }

    // Row indices are derived from the visible section order instead of hardcoded
    // positions. Reordering sections in Settings therefore keeps focus tracking,
    // scroll targets and per-row animations correct.
    val rowIndexBySection = remember(visibleSectionOrder, appRows.size) {
        val map = mutableMapOf<String, Int>()
        var cursor = 0
        visibleSectionOrder.forEach { key ->
            map[key] = cursor
            cursor += when (key) {
                "apps" -> appRows.size
                else -> 1
            }
        }
        map
    }
    val recommendationsRowIndex = rowIndexBySection["recommendations"]
    val favoritesRowIndex = rowIndexBySection["favorites"] ?: 0
    val appsRowIndex = rowIndexBySection["apps"] ?: 0
    val inputsRowIndex = rowIndexBySection["inputs"] ?: (appsRowIndex + appRows.size)
    val gamesRowIndex = rowIndexBySection["games"] ?: (inputsRowIndex + 1)
    // During a reorder, focus may temporarily detach and reattach to the card's new cell.
    // Keep section styling anchored to the original section until move mode ends.
    val visualFocusedRowIndex = if (moveModePackage != null) {
        moveModeStartFocusedRowIndex
    } else {
        focusedRowIndex
    }
    val visualFocusedAppsRowOffset = visualFocusedRowIndex - appsRowIndex

    // Requesters survive reordering by following the app package instead of a grid cell.
    // This prevents focus from dropping temporarily when a card changes row/column.
    val appFocusRequesterCache = remember { mutableMapOf<String, FocusRequester>() }
    val appFocusRequesters = remember(appRows, normalizedMaxAppsPerRow) {
        appRows.map { row ->
            List(normalizedMaxAppsPerRow) { column ->
                row.getOrNull(column)?.packageName?.let { packageName ->
                    appFocusRequesterCache.getOrPut(packageName) { FocusRequester() }
                } ?: FocusRequester()
            }
        }
    }
    val favoriteFocusKeys = favoriteRowApps.map { it.packageName }
    val favoriteFocusRequesterCache = remember { mutableMapOf<String, FocusRequester>() }
    val favoriteFocusRequesters = remember(favoriteFocusKeys) {
        favoriteRowApps.map { app ->
            favoriteFocusRequesterCache.getOrPut(app.packageName) { FocusRequester() }
        }
    }
    val inputFocusKeys = tvInputs.map { it.id }
    val inputFocusRequesters = remember(inputFocusKeys) {
        List(inputFocusKeys.size) { FocusRequester() }
    }
    val gameFocusKeys = games.map { it.packageName }
    val gameFocusRequesterCache = remember { mutableMapOf<String, FocusRequester>() }
    val gameFocusRequesters = remember(gameFocusKeys) {
        games.map { game ->
            gameFocusRequesterCache.getOrPut(game.packageName) { FocusRequester() }
        }
    }
    val providerFocusRequesters = remember(providerGroups) {
        providerGroups.associate { group ->
            group.packageName to List(group.channels.size) {
                FocusRequester()
            }
        }
    }

    // Find the nearest real app in a row, avoiding empty slots and requesters that
    // are not attached to a focusable card.
    fun findFocusableAppRequester(rowOffset: Int, preferredColumn: Int): FocusRequester? {
        val row = appRows.getOrNull(rowOffset) ?: return null
        if (row.isEmpty()) return null
        val startColumn = preferredColumn.coerceIn(0, row.lastIndex)
        for (distance in 0..row.lastIndex) {
            val leftColumn = startColumn - distance
            if (leftColumn >= 0 && row.getOrNull(leftColumn)?.icon != null) {
                return appFocusRequesters.getOrNull(rowOffset)?.getOrNull(leftColumn)
            }
            val rightColumn = startColumn + distance
            if (distance > 0 && rightColumn < row.size && row.getOrNull(rightColumn)?.icon != null) {
                return appFocusRequesters.getOrNull(rowOffset)?.getOrNull(rightColumn)
            }
        }
        return null
    }

    fun findFocusableFavoriteRequester(preferredIndex: Int): FocusRequester? {
        if (favoriteFocusRequesters.isEmpty()) return null
        return favoriteFocusRequesters[preferredIndex.coerceIn(0, favoriteFocusRequesters.lastIndex)]
    }

    fun findFocusableGameRequester(preferredIndex: Int): FocusRequester? {
        if (games.isEmpty()) return null
        val startIndex = preferredIndex.coerceIn(0, games.lastIndex)
        for (distance in 0..games.lastIndex) {
            val leftIndex = startIndex - distance
            if (leftIndex >= 0 && games.getOrNull(leftIndex)?.icon != null) {
                return gameFocusRequesters.getOrNull(leftIndex)
            }
            val rightIndex = startIndex + distance
            if (distance > 0 && rightIndex < games.size && games.getOrNull(rightIndex)?.icon != null) {
                return gameFocusRequesters.getOrNull(rightIndex)
            }
        }
        return null
    }

    fun sectionNeighborRequester(
        currentSection: String,
        moveUp: Boolean,
        preferredIndex: Int
    ): FocusRequester? {
        // Из входов вниз — к первой группе каналов.
        if (!moveUp && currentSection == "inputs" &&
            providerGroups.isNotEmpty()
        ) {
            val group = providerGroups.first()
            val requesters =
                providerFocusRequesters[group.packageName].orEmpty()

            if (requesters.isNotEmpty()) {
                val index = (
                        lastFocusedProviderIndices[group.packageName] ?: 0
                        ).coerceIn(0, requesters.lastIndex)

                return requesters[index]
            }
        }

        val currentIndex = visibleSectionOrder.indexOf(currentSection)
        if (currentIndex < 0) return null
        val targetIndex = currentIndex + if (moveUp) -1 else 1
        val targetSection = visibleSectionOrder.getOrNull(targetIndex) ?: return null
        return when (targetSection) {
            "favorites" -> findFocusableFavoriteRequester(lastFocusedFavoriteIndex)
            "apps" -> {
                if (appRows.isEmpty()) {
                    null
                } else {
                    val targetRow = lastFocusedAppsRowOffset.coerceIn(0, appRows.lastIndex)
                    findFocusableAppRequester(
                        rowOffset = targetRow,
                        preferredColumn = lastFocusedAppsColumn
                    )
                }
            }
            "inputs" -> if (inputFocusRequesters.isNotEmpty()) {
                inputFocusRequesters[lastFocusedInputIndex.coerceIn(0, inputFocusRequesters.lastIndex)]
            } else null
            "games" -> findFocusableGameRequester(lastFocusedGameIndex)
            else -> null
        }
    }

    // Focus neighbours of every grid cell, computed once per data change. Every
    // DPAD move recomposes the whole grid; re-running these searches for every
    // card each time dominated the main thread on TV boxes.
    val gridNeighborCache = remember(appRows, appFocusRequesters) {
        fun requesterAt(row: Int, col: Int) =
            appFocusRequesters.getOrNull(row)?.getOrNull(col)

        fun searchVertical(targetRow: Int, col: Int): FocusRequester? {
            val targetApps = appRows.getOrNull(targetRow) ?: return null
            val clampedCol = col.coerceIn(0, (targetApps.size - 1).coerceAtLeast(0))
            if (targetApps.getOrNull(clampedCol) != null) {
                return requesterAt(targetRow, clampedCol)
            }
            var dist = 1
            while (true) {
                val leftCol = clampedCol - dist
                val rightCol = clampedCol + dist
                val hasLeft = leftCol >= 0 && targetApps.getOrNull(leftCol) != null
                val hasRight = rightCol < targetApps.size && targetApps.getOrNull(rightCol) != null
                when {
                    hasLeft && hasRight ->
                        return requesterAt(
                            targetRow,
                            if ((col - leftCol) <= (rightCol - col)) leftCol else rightCol
                        )
                    hasLeft -> return requesterAt(targetRow, leftCol)
                    hasRight -> return requesterAt(targetRow, rightCol)
                }
                if (leftCol < 0 && rightCol >= targetApps.size) return null
                dist++
            }
        }

        appRows.mapIndexed { rowOffset, rowApps ->
            List(normalizedMaxAppsPerRow) { slotIndex ->
                val prev: FocusRequester? = run {
                    var col = slotIndex - 1
                    while (col >= 0) {
                        if (rowApps.getOrNull(col) != null) return@run requesterAt(rowOffset, col)
                        col--
                    }
                    null
                }
                val next: FocusRequester? = run {
                    var col = slotIndex + 1
                    while (col < rowApps.size) {
                        if (rowApps.getOrNull(col) != null) return@run requesterAt(rowOffset, col)
                        col++
                    }
                    null
                }
                GridNeighbors(
                    prev = prev,
                    next = next,
                    up = if (rowOffset > 0) searchVertical(rowOffset - 1, slotIndex) else null,
                    down = if (rowOffset < appRows.lastIndex) {
                        searchVertical(rowOffset + 1, slotIndex)
                    } else null
                )
            }
        }
    }


    // After a live reorder, the composable may be re-created in another grid slot.
    // Request focus again by package name so the moving card stays selected.
    LaunchedEffect(
        moveModePackage,
        moveModeOriginSection,
        apps,
        games,
        favoriteRowApps,
        normalizedMaxAppsPerRow
    ) {
        val packageToKeepFocused = moveModePackage ?: return@LaunchedEffect
        // Wait for the reordered card to be recomposed and its FocusRequester attached.
        withFrameNanos { }
        val requester = when (moveModeOriginSection) {
            "favorites" -> {
                val index = favoriteRowApps.indexOfFirst { it.packageName == packageToKeepFocused }
                favoriteFocusRequesters.getOrNull(index)
            }
            "apps" -> {
                val index = apps.indexOfFirst { it.packageName == packageToKeepFocused }
                if (index >= 0) {
                    findFocusableAppRequester(index / normalizedMaxAppsPerRow, index % normalizedMaxAppsPerRow)
                } else null
            }
            "games" -> {
                val index = games.indexOfFirst { it.packageName == packageToKeepFocused }
                gameFocusRequesters.getOrNull(index)
            }
            else -> null
        }
        runCatching { requester?.requestFocus() }
    }

    // Adding the first favorite creates a new focusable row. Keep focus on the card
    // whose context menu was used, rather than letting Compose move focus into the
    // new row and consequently shifting the whole launcher to another focus target.
    LaunchedEffect(
        favoriteFocusRestorePackage,
        favoriteFocusRestoreSection,
        favoritePackages,
        apps,
        games,
        favoriteRowApps,
        normalizedMaxAppsPerRow
    ) {
        val packageToRestore = favoriteFocusRestorePackage ?: return@LaunchedEffect
        withFrameNanos { }
        val requester = when (favoriteFocusRestoreSection) {
            "apps" -> {
                val index = apps.indexOfFirst { it.packageName == packageToRestore }
                if (index >= 0) {
                    findFocusableAppRequester(index / normalizedMaxAppsPerRow, index % normalizedMaxAppsPerRow)
                } else null
            }
            "games" -> {
                val index = games.indexOfFirst { it.packageName == packageToRestore }
                gameFocusRequesters.getOrNull(index)
            }
            "favorites" -> {
                val index = favoriteRowApps.indexOfFirst { it.packageName == packageToRestore }
                favoriteFocusRequesters.getOrNull(index)
            }
            else -> null
        }
        val restored = runCatching { requester?.requestFocus() ?: false }.getOrDefault(false)
        if (restored) {
            favoriteFocusRestorePackage = null
            favoriteFocusRestoreSection = null
        }
    }

    val density = LocalDensity.current

    val appCardHorizontalGap = 6.dp
    val appCardVerticalGap = 7.dp
    val appCardWidth = 130.dp
    val appCardHeight = 74.dp

    // Сдвиг ряда входов вправо в клетках (клетка = ширина карточки + зазор).
    val inputsRowShiftCells = 0.05f
    val inputsRowShift = (appCardWidth + appCardHorizontalGap) * inputsRowShiftCells

    // Полные модификаторы карточек кешируются, чтобы карточки сетки пропускались
    // рекомпозицией (skippable) при навигации пультом: иначе сотни карточек
    // пересобирались на каждое нажатие только из-за новых экземпляров Modifier.
    // focusProperties читает состояние лениво, в момент поиска фокуса, поэтому
    // граничные переходы к соседним секциям остаются живыми.
    val gridCardModifiers = remember(
        gridNeighborCache,
        appFocusRequesters,
        visibleSectionOrder,
        games,
        providerGroups,
        inputFocusRequesters,
        favoriteFocusRequesters,
        gameFocusRequesters,
        providerFocusRequesters
    ) {
        appRows.indices.map { rowOffset ->
            List(normalizedMaxAppsPerRow) { slotIndex ->
                Modifier
                    .focusRequester(appFocusRequesters[rowOffset][slotIndex])
                    .focusProperties {
                        val n = gridNeighborCache.getOrNull(rowOffset)?.getOrNull(slotIndex)
                        if (n?.prev != null) left = n.prev
                        if (n?.next != null) right = n.next
                        val upTarget = n?.up
                            ?: sectionNeighborRequester("apps", moveUp = true, preferredIndex = slotIndex)
                        val downTarget = n?.down
                            ?: sectionNeighborRequester("apps", moveUp = false, preferredIndex = slotIndex)
                        if (upTarget != null) up = upTarget
                        if (downTarget != null) down = downTarget
                    }
                    .size(width = appCardWidth, height = appCardHeight)
            }
        }
    }

    val appsAnchorHeight = 85.dp
    val appRowHeight = appCardHeight
    val appRowGap = appCardVerticalGap
    val appRowStep = appRowHeight + appRowGap
    val appSectionHeight = appRowHeight * appRows.size.toFloat() +
            appRowGap * (appRows.size - 1).coerceAtLeast(0).toFloat()
    val isAppsSectionActive = visualFocusedRowIndex >= appsRowIndex && visualFocusedRowIndex < inputsRowIndex

    var rootHeightPx by remember { mutableIntStateOf(0) }
    val recommendationsAreaHeight = 270.dp
    val recommendationsHeightPx = with(density) { recommendationsAreaHeight.toPx() }

    // One shared stack origin: sections flow in visibleSectionOrder from this
    // point. No section (including Apps or Recommendations) is used as an anchor.
    val defaultRecommendationsTopPx = rootHeightPx.toFloat() - recommendationsHeightPx.toFloat() -
            with(density) { 117.dp.toPx() }
    // Cache derived layout data so ordinary focus/recomposition updates do not
    // recreate the section-height and section-position maps every time.
    val sectionHeightsPx = remember(recommendationsHeightPx, appSectionHeight, density) {
        mapOf(
            "recommendations" to recommendationsHeightPx.toFloat(),
            "favorites" to with(density) { 85.dp.toPx() },
            "apps" to with(density) { appSectionHeight.toPx() },
            "inputs" to with(density) { 85.dp.toPx() },
            "games" to with(density) { 85.dp.toPx() }
        )
    }

    // Уплотняем нижние секции только при фокусе на рекомендациях.
    val compactLowerSections =
        recommendationsRowIndex != null && visualFocusedRowIndex == recommendationsRowIndex
    val compactSectionGap = 8.dp

    fun sectionGapPx(
        previous: String,
        next: String,
        compact: Boolean
    ): Float = with(density) {
        when {
            previous == "inputs" &&
                    next == "games" &&
                    providerGroups.isNotEmpty() -> {
                val channelStep =
                    (providerRowHeight + providerRowGap).toPx()
                if (compact) {
                    compactSectionGap.toPx() +
                            providerRowHeight.toPx() +
                            channelStep * (providerGroups.size - 1).coerceAtLeast(0)
                } else {
                    48.dp.toPx() +
                            channelStep * providerGroups.size
                }
            }

            compact -> compactSectionGap.toPx()

            previous == "recommendations" &&
                    next in setOf("favorites", "apps") -> 16.dp.toPx()

            previous == "favorites" && next == "apps" -> 16.dp.toPx()

            previous == "apps" && next == "inputs" -> 24.dp.toPx()

            previous == "inputs" && next == "games" -> (-3).dp.toPx()

            previous == "games" && next == "apps" -> 8.dp.toPx()

            else -> 24.dp.toPx()
        }
    }

    // Layout positions are ALWAYS the normal (non-compact) ones: entering or
    // leaving recommendations must not relayout any section. The compact shift
    // is applied as a draw-time translationY, so the whole lower half slides as
    // GPU layers instead of jumping through a full relayout of every section.
    // Recommendations are the fixed vertical anchor.
    // Sections before them are laid out upwards, sections after them downwards.
    fun computeSectionPositions(compact: Boolean): Map<String, Float> {
        val positions = mutableMapOf<String, Float>()
        val anchorIndex = layoutSectionOrder.indexOf("recommendations")

        if (anchorIndex >= 0) {
            positions["recommendations"] = defaultRecommendationsTopPx

            // Секции после рекомендаций.
            if (anchorIndex < layoutSectionOrder.lastIndex) {
                for (index in anchorIndex + 1..layoutSectionOrder.lastIndex) {
                    val previous = layoutSectionOrder[index - 1]
                    val next = layoutSectionOrder[index]

                    positions[next] = positions.getValue(previous) +
                            sectionHeightsPx.getValue(previous) +
                            sectionGapPx(previous, next, compact)
                }
            }

            // Секции перед рекомендациями.
            if (anchorIndex > 0) {
                for (index in anchorIndex - 1 downTo 0) {
                    val previous = layoutSectionOrder[index]
                    val next = layoutSectionOrder[index + 1]

                    positions[previous] = positions.getValue(next) -
                            sectionHeightsPx.getValue(previous) -
                            sectionGapPx(previous, next, compact)
                }
            }
        } else if (layoutSectionOrder.isNotEmpty()) {
            positions[layoutSectionOrder.first()] = defaultRecommendationsTopPx

            for (index in 0 until layoutSectionOrder.lastIndex) {
                val previous = layoutSectionOrder[index]
                val next = layoutSectionOrder[index + 1]

                positions[next] = positions.getValue(previous) +
                        sectionHeightsPx.getValue(previous) +
                        sectionGapPx(previous, next, compact)
            }
        }

        val displayedOffsetPx = with(density) { 16.dp.toPx() }
        val topClearancePx = with(density) { 112.dp.toPx() } + displayedOffsetPx
        val topmostKey = layoutSectionOrder.firstOrNull()
        if (topmostKey != null && topmostKey != "recommendations") {
            val overflow = topClearancePx - positions.getValue(topmostKey)
            if (overflow > 0f) {
                // Сдвигаем всю раскладку целиком, чтобы сохранить зазоры между секциями.
                for (key in positions.keys.toList()) {
                    positions[key] = positions.getValue(key) + overflow
                }
            }
        }

        return positions
    }

    val normalPositions = remember(
        layoutSectionOrder,
        sectionHeightsPx,
        defaultRecommendationsTopPx,
        providerGroups,
        providerRowHeight,
        providerRowGap
    ) { computeSectionPositions(compact = false) }

    val compactPositions = remember(
        layoutSectionOrder,
        sectionHeightsPx,
        defaultRecommendationsTopPx,
        providerGroups,
        providerRowHeight,
        providerRowGap
    ) { computeSectionPositions(compact = true) }

    // 0 = обычный режим, 1 = уплотнённый. Анимируется: секции «подплывают»
    // слоями, а не прыгают раскладкой.
    val compactFactor by animateFloatAsState(
        targetValue = if (compactLowerSections) 1f else 0f,
        animationSpec = tween(
            durationMillis = 300,
            easing = CubicBezierEasing(0.0f, 0.25f, 0.25f, 1.0f)
        ),
        label = "CompactFactor"
    )

    fun compactDelta(key: String): Float =
        ((compactPositions[key] ?: normalPositions[key] ?: 0f) -
                (normalPositions[key] ?: 0f)) * compactFactor

    val lowerSectionsOffsetPx = with(density) { 16.dp.toPx() }

    val sectionTopPositionsPx = normalPositions.mapValues { (key, topPx) ->
        if (key == "recommendations") topPx
        else topPx - lowerSectionsOffsetPx
    }
    // Раскладочные (статические) позиции — для offset секций.
    val favoritesRowTopPx = sectionTopPositionsPx["favorites"] ?: defaultRecommendationsTopPx
    val appsRowTopPx = sectionTopPositionsPx["apps"] ?: defaultRecommendationsTopPx

    val inputsRowTopPx = sectionTopPositionsPx["inputs"] ?: (
            appsRowTopPx +
                    with(density) { appSectionHeight.toPx() } +
                    with(density) { 24.dp.toPx() }
            )

    val gamesRowTopPx = sectionTopPositionsPx["games"] ?: (
            appsRowTopPx +
                    with(density) { appSectionHeight.toPx() } +
                    with(density) { 24.dp.toPx() }
            )

    // Берём позицию из раскладки: там уже учтён сдвиг верхних рядов, чтобы рекомендации не наезжали на приложения.
    val recommendationsTopPx = normalPositions["recommendations"] ?: defaultRecommendationsTopPx

    val providerRowsStartPx = inputsRowTopPx +
            with(density) { 85.dp.toPx() } +
            with(density) { 24.dp.toPx() }

// Ряды каналов находятся между входами и играми.
    val providerRowStepPx = with(density) {
        (providerRowHeight + providerRowGap).toPx()
    }

    // Раскладочные позиции рядов каналов (статические).
    val providerRowPositions = remember(
        providerGroups,
        providerRowsStartPx,
        providerRowStepPx
    ) {
        providerGroups.mapIndexed { index, group ->
            group.packageName to (
                    providerRowsStartPx + providerRowStepPx * index
                    )
        }.toMap()
    }

    // Позиции рядов каналов для таргетинга фокуса (статические — как у секций).

    val focusLineYpx = rootHeightPx * 0.5f
    val focusedAppsRowOffset = focusedRowIndex - appsRowIndex
    // The app rows have a fixed layout step, so calculate their unshifted Y directly.
    // This keeps the target independent from the foreground's current translation.
    val focusedAppsRowTopPx = if (
        rootHeightPx > 0 && focusedAppsRowOffset in appRows.indices
    ) {
        appsRowTopPx + with(density) {
            (appRowStep * focusedAppsRowOffset.toFloat()).toPx()
        }
    } else {
        Float.NaN
    }
    val appCardHalfHeightPx = with(density) { appCardHeight.toPx() / 2f }
    val appsSectionHalfHeightPx = with(density) { appSectionHeight.toPx() / 2f }
    val gamesCardHalfHeightPx = with(density) { 74.dp.toPx() / 2f }
    val focusedProviderRowTopPx = focusedProviderPackage
        ?.let { packageName -> providerRowPositions[packageName] }
    val contentTargetPx = when {
        rootHeightPx <= 0 -> 0f

        focusedProviderRowTopPx != null ->
            focusLineYpx -
                    focusedProviderRowTopPx -
                    with(density) { 64.dp.toPx() }

        hasFavoritesSection && focusedRowIndex == favoritesRowIndex ->
            focusLineYpx - favoritesRowTopPx - appCardHalfHeightPx
        focusedAppsRowOffset in appRows.indices ->
            focusLineYpx - appsRowTopPx - appsSectionHalfHeightPx
        hasInputsSection && focusedRowIndex == inputsRowIndex ->
            focusLineYpx - inputsRowTopPx - appCardHalfHeightPx
        focusedRowIndex == gamesRowIndex ->
            focusLineYpx - gamesRowTopPx - gamesCardHalfHeightPx
        recommendationsRowIndex != null && focusedRowIndex == recommendationsRowIndex -> 0f
        else -> 0f
    }
    val activeSectionKey = when {
        visualFocusedAppsRowOffset in appRows.indices -> appsRowIndex // Apps, including all wrapped lines
        hasInputsSection && visualFocusedRowIndex == inputsRowIndex -> inputsRowIndex // Inputs
        games.isNotEmpty() && visualFocusedRowIndex == gamesRowIndex -> gamesRowIndex // Games
        hasFavoritesSection && visualFocusedRowIndex == favoritesRowIndex -> favoritesRowIndex // Favorites
        recommendationsRowIndex != null && visualFocusedRowIndex == recommendationsRowIndex -> recommendationsRowIndex // Recommendations
        else -> -1 // Top controls / no section
    }

    val activeSectionId = when {
        hasFavoritesSection && visualFocusedRowIndex == favoritesRowIndex -> "favorites"
        visualFocusedAppsRowOffset in appRows.indices -> "apps"
        hasInputsSection && visualFocusedRowIndex == inputsRowIndex -> "inputs"
        games.isNotEmpty() && visualFocusedRowIndex == gamesRowIndex -> "games"
        recommendationsRowIndex != null &&
                visualFocusedRowIndex == recommendationsRowIndex -> "recommendations"
        else -> null
    }
    // Визуальный уход предыдущего раздела при смене фокуса.
    var outgoingSectionId by remember {
        mutableStateOf<String?>(null)
    }

    val outgoingSectionOffset = remember {
        Animatable(0f)
    }

    val outgoingSectionAlpha = remember {
        Animatable(1f)
    }

    LaunchedEffect(Unit) {
        var previousSectionId: String? = activeSectionId

        snapshotFlow { activeSectionId }
            .collect { currentSectionId ->
                if (currentSectionId == previousSectionId) {
                    return@collect
                }

                val sectionToAnimate = previousSectionId
                previousSectionId = currentSectionId

                if (sectionToAnimate == null) {
                    return@collect
                }

// Рекомендации перемещаются вверх через recommendationsSeparationState.
// Не запускаем для них встречную анимацию вниз.
                if (sectionToAnimate == "recommendations") {
                    outgoingSectionId = null
                    return@collect
                }

                outgoingSectionOffset.snapTo(0f)
                outgoingSectionAlpha.snapTo(1f)
                outgoingSectionId = sectionToAnimate

                coroutineScope {
                    launch {
                        outgoingSectionOffset.animateTo(
                            targetValue = with(density) { 42.dp.toPx() },
                            animationSpec = tween(
                                durationMillis = 300,
                                easing = FastOutLinearInEasing
                            )
                        )
                    }

                    launch {
                        outgoingSectionAlpha.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(
                                durationMillis = 300,
                                easing = FastOutLinearInEasing
                            )
                        )
                    }
                }

                outgoingSectionOffset.snapTo(0f)
                outgoingSectionAlpha.snapTo(1f)
                outgoingSectionId = null
            }
    }

    // Для заголовков используем именно события реального фокуса, а не расчёт индексов строк.
    val titleSectionId = when (activeRowTitle) {
        "Избранное" -> "favorites"
        "Приложения" -> "apps"
        "Входы" -> "inputs"
        "Игры" -> "games"
        else -> null
    }
    // Заголовки нижних секций скрываем только пока реальный фокус находится
    // на рекомендациях. В обычной навигации используем focusedRowIndex напрямую:
    // visualFocusedRowIndex намеренно фиксируется во время перемещения карточек.
    val hideLowerSectionTitles =
        recommendationsRowIndex != null && visualFocusedRowIndex == recommendationsRowIndex

    // Keep inactive sections separated from the active one using the configured order.
    val sectionGap = 50.dp
    fun targetSectionSeparation(sectionKey: String): Dp {
        // Keep inter-section offsets based on the section where movement began.
        // Otherwise focus callbacks during reordering can animate neighbouring rows.
        val activeKey = (if (moveModePackage != null) moveModeOriginSection else activeSectionId)
            ?: return 0.dp

// При фокусе на рекомендациях нижние секции образуют единую сетку.
        if (activeKey == "recommendations") return 12.dp

        val activeIndex = visibleSectionOrder.indexOf(activeKey)
        val targetIndex = visibleSectionOrder.indexOf(sectionKey)
        if (activeIndex < 0 || targetIndex < 0 || activeIndex == targetIndex) return 0.dp
        val distance = kotlin.math.abs(targetIndex - activeIndex)
        val amount = sectionGap * distance.toFloat()
        return if (targetIndex < activeIndex) -amount else amount
    }


    val recommendationsSeparationState = animateDpAsState(
        targetValue = if (moveModePackage != null) {
            moveModeLockedSectionOffsets?.get("recommendations")
                ?: targetSectionSeparation("recommendations")
        } else {
            targetSectionSeparation("recommendations")
        },

        animationSpec = tween(
            durationMillis = 420,
            easing = CubicBezierEasing(0.0f, 0.25f, 0.25f, 1.0f)
        ),
        label = "RecommendationsSeparation"
    )
    val favoritesSeparationState = animateDpAsState(
        targetValue = if (moveModePackage != null) {
            moveModeLockedSectionOffsets?.get("favorites")
                ?: targetSectionSeparation("favorites")
        } else {
            targetSectionSeparation("favorites")
        },

        animationSpec = tween(
            durationMillis = 420,
            easing = CubicBezierEasing(0.0f, 0.25f, 0.25f, 1.0f)
        ),
        label = "FavoritesSeparation"
    )

    val contentOffset = remember { Animatable(0f) }
    val appsSeparationState = animateDpAsState(
        targetValue = if (moveModePackage != null) {
            moveModeLockedSectionOffsets?.get("apps")
                ?: targetSectionSeparation("apps")
        } else {
            targetSectionSeparation("apps")
        },


        animationSpec = tween(
            durationMillis = 420,
            easing = CubicBezierEasing(0.0f, 0.25f, 0.25f, 1.0f)
        ),
        label = "AppsSeparation"
    )

    val inputsSeparationState = animateDpAsState(
        targetValue = if (moveModePackage != null) {
            moveModeLockedSectionOffsets?.get("inputs")
                ?: targetSectionSeparation("inputs")
        } else {
            targetSectionSeparation("inputs")
        },

        animationSpec = tween(
            durationMillis = 420,
            easing = CubicBezierEasing(0.0f, 0.25f, 0.25f, 1.0f)
        ),
        label = "InputsSeparation"
    )

    val gamesSeparationState = animateDpAsState(
        targetValue = if (moveModePackage != null) {
            moveModeLockedSectionOffsets?.get("games")
                ?: targetSectionSeparation("games")
        } else {
            targetSectionSeparation("games")
        },

        animationSpec = tween(
            durationMillis = 420,
            easing = CubicBezierEasing(0.0f, 0.25f, 0.25f, 1.0f)
        ),
        label = "GamesSeparation"
    )
    // Keep the existing screen-position animation unchanged during normal navigation.
    // While a card is being rearranged, however, focus may cross app rows and update
    // contentTargetPx. Freeze the current whole-screen offset in move mode so only the
    // card arrangement changes; when move mode ends, normal positioning resumes.

    // A settings reorder must not translate the whole launcher.
    val latestFocusTarget = rememberUpdatedState(
        Triple(activeSectionKey, contentTargetPx, moveModePackage != null) to sectionOrder
    )

    LaunchedEffect(Unit) {
        var firstTarget = true
        var previousActiveSectionKey: Int? = null
        var previousSectionOrder: List<String>? = null

        snapshotFlow { latestFocusTarget.value }
            .collectLatest { (focusTarget, currentSectionOrder) ->
                val (_, targetPx, isRearranging) = focusTarget

                val sectionOrderChanged =
                    previousSectionOrder != null &&
                            previousSectionOrder != currentSectionOrder

                previousSectionOrder = currentSectionOrder

                if (isRearranging) {
                    contentOffset.stop()
                    return@collectLatest
                }

                if (sectionOrderChanged) {
                    // A section reorder changes the geometry of every row. The previous
                    // focus offset was calculated for the old geometry; keeping it makes
                    // the entire launcher jump when a section is moved to the top.
                    // Reset only this stale translation, then let normal focus navigation
                    // calculate a fresh target on the next focus change.
                    contentOffset.snapTo(0f)
                    firstTarget = false
                    return@collectLatest
                }

                val sameSection = previousActiveSectionKey == focusTarget.first
                previousActiveSectionKey = focusTarget.first

                // Переход между рядами одного раздела приложений не двигает интерфейс.
                if (sameSection && !firstTarget && focusTarget.first == appsRowIndex && focusedProviderPackage == null) {
                    return@collectLatest
                }

                if (sameSection && !firstTarget) {
                    if (kotlin.math.abs(contentOffset.value - targetPx) > 1f) {
                        contentOffset.animateTo(
                            targetValue = targetPx,
                            animationSpec = tween(
                                durationMillis = 180,
                                easing = FastOutSlowInEasing
                            )
                        )
                    }
                    return@collectLatest
                }
                if (firstTarget) {
                    firstTarget = false
                    contentOffset.snapTo(targetPx)
                } else if (kotlin.math.abs(contentOffset.value - targetPx) > 1f) {
                    contentOffset.animateTo(
                        targetPx,
                        animationSpec = tween(
                            durationMillis = 180,
                            easing = FastOutSlowInEasing
                        )
                    )
                }
            }
    }

    // Hard-lock the rendered translation during move mode. Stopping Animatable alone is not
    // enough if focus changes produce new targets while cards are being reordered.

    // Capture the wallpaper parallax target only when the active section changes.
    // Movement between multiple app lines therefore cannot move the wallpaper.
    var stableBackgroundTargetPx by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(activeSectionKey, sectionOrder) {
        stableBackgroundTargetPx = when {
            hasFavoritesSection && activeSectionKey == favoritesRowIndex -> with(density) { (-30).dp.toPx() }
            activeSectionKey == appsRowIndex -> contentTargetPx * 0.27f
            hasInputsSection && activeSectionKey == inputsRowIndex -> contentTargetPx * 0.27f
            games.isNotEmpty() && activeSectionKey == gamesRowIndex -> contentTargetPx * 0.28f
            else -> 0f
        }
    }
    val bgOffsetY by animateFloatAsState(
        targetValue = if (moveModePackage != null && moveModeLockedBackgroundOffsetPx.isFinite()) {
            moveModeLockedBackgroundOffsetPx
        } else stableBackgroundTargetPx,
        animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing),
        label = "BgParallax"
    )

    val recommendationsRowScale by animateFloatAsState(
        targetValue = if (recommendationsRowIndex != null && visualFocusedRowIndex == recommendationsRowIndex) 1.02f else 0.98f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "RecommendationsRowScale"
    )
    val recommendationsRowAlpha by animateFloatAsState(
        targetValue = if (recommendationsRowIndex != null && visualFocusedRowIndex == recommendationsRowIndex) 1f else 0.74f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "RecommendationsRowAlpha"
    )
    // Масштаб рядов от ширины экрана: без фокуса видно 7,5 карточек, в фокусе 6.
    val screenWidthDp = LocalConfiguration.current.screenWidthDp.toFloat()
    val cardStepDp = (appCardWidth + appCardHorizontalGap).value
    val inactiveRowScale = screenWidthDp / (7.5f * cardStepDp)
    val activeRowScale = screenWidthDp / (6f * cardStepDp)
    val favoritesRowScale by animateFloatAsState(
        targetValue = if (hasFavoritesSection && visualFocusedRowIndex == favoritesRowIndex) 1.02f else 0.98f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "FavoritesRowScale"
    )
    val favoritesRowAlpha by animateFloatAsState(
        targetValue = if (hasFavoritesSection && visualFocusedRowIndex == favoritesRowIndex) 1f else 0.74f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "FavoritesRowAlpha"
    )
    // This state exists even while the row is absent, so the first favorite fades
    // in instead of popping into the layout at full opacity.
    val favoritesRowEntranceAlpha by animateFloatAsState(
        targetValue = if (hasFavoritesSection) 1f else 0f,
        animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
        label = "FavoritesRowEntranceAlpha"
    )
    val appsRowScale by animateFloatAsState(
        targetValue = if (isAppsSectionActive) 1.02f else 1f,
        animationSpec = tween(
            durationMillis = 220,
            easing = FastOutSlowInEasing
        ),
        label = "AppsRowScale"
    )
    val appsRowAlpha by animateFloatAsState(
        targetValue = if (isAppsSectionActive) 1f else 0.74f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "AppsRowAlpha"
    )
    val inputsRowScale by animateFloatAsState(
        targetValue = if (hasInputsSection && visualFocusedRowIndex == inputsRowIndex) 1.02f else 1f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "InputsRowScale"
    )
    val inputsRowAlpha by animateFloatAsState(
        targetValue = if (hasInputsSection && visualFocusedRowIndex == inputsRowIndex) 1f else 0.74f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "InputsRowAlpha"
    )
    val gamesRowScale by animateFloatAsState(
        targetValue = if (visualFocusedRowIndex == gamesRowIndex) 1.02f else 0.98f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "GamesRowScale"
    )
    val gamesRowAlpha by animateFloatAsState(
        targetValue = if (visualFocusedRowIndex == gamesRowIndex) 1f else 0.74f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "GamesRowAlpha"
    )

    var promoBanners by remember { mutableStateOf(emptyList<PromoBanner>()) }

    LaunchedEffect(Unit) {
        // Баннеры и их пропорции загружаются параллельно, а не по одному.
        promoBanners = runCatching {
            coroutineScope {
                FirebaseAdsRepository.fetchBanners().map { remoteBanner ->
                    async {
                        val aspectRatio = if (remoteBanner.isVertical) {
                            16f / 9f
                        } else {
                            resolveBannerAspectRatio(context, remoteBanner.imageUrl)
                        }
                        PromoBanner(
                            id = remoteBanner.id,
                            title = remoteBanner.title,
                            brand = remoteBanner.brand,
                            description = remoteBanner.description,
                            bannerResId = R.drawable.bg_default,
                            isVertical = remoteBanner.isVertical,
                            onClick = {
                                val clickUrl = remoteBanner.clickUrl
                                if (!clickUrl.isNullOrBlank()) {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(clickUrl))
                                        )
                                    }.onFailure { error ->
                                        Log.w("FirebaseAds", "Не удалось открыть рекламную ссылку", error)
                                    }
                                }
                            },
                            imageUrl = remoteBanner.imageUrl,
                            aspectRatio = aspectRatio
                        )
                    }
                }.awaitAll()
            }
        }.onFailure { error ->
            Log.w("FirebaseAds", "Не удалось загрузить баннеры; продолжаем без рекламы", error)
        }.getOrDefault(emptyList())
    }

    val mixChannelIdsSnapshot by remember(mixChannelIds) {
        derivedStateOf { mixChannelIds.toList() }
    }

    val mixedPrograms = remember(channels, mixChannelIdsSnapshot) {
        if (channels.isEmpty()) {
            emptyList()
        } else {
            val allPrograms = mutableListOf<LiveProgramInfo>()
            channels.forEach { allPrograms.addAll(it.programs) }

            val watchNext = allPrograms
                .filter { it.channelId == -1L }
                .sortedByDescending { it.playbackPositionMillis }

            val otherPrograms = allPrograms
                .filter { it.channelId != -1L }
                .distinctBy { it.title }

            fun isProgramInMix(program: LiveProgramInfo): Boolean {
                val isTvirl = program.channelName?.contains("TViRL", ignoreCase = true) == true
                return if (isTvirl) {
                    mixChannelIdsSnapshot.contains(-999L) || mixChannelIdsSnapshot.contains(program.channelId)
                } else {
                    mixChannelIdsSnapshot.contains(program.channelId)
                }
            }

            val shuffledPart = otherPrograms
                .filter { isProgramInMix(it) }
                .shuffled()

            val sequentialPart = otherPrograms
                .filter { !isProgramInMix(it) }
                .groupBy { it.channelName ?: "Другое" }
                .values
                .flatten()

            watchNext + shuffledPart + sequentialPart
        }
    }

    val recommendationFeedItems = remember(mixedPrograms, promoBanners) {
        val feed = mutableListOf<RecommendationFeedItem>()
        val programs = mixedPrograms.take(50)
        var bannerIndex = 0

        programs.forEachIndexed { index, program ->
            val programKey = program.intentUri?.toString()
                ?: "${program.channelId}_${program.id}"
            feed += RecommendationFeedItem.Program(program, "program:$programKey")

            if ((index + 1) % 4 == 0 && bannerIndex < promoBanners.size) {
                feed += RecommendationFeedItem.Advertisement(promoBanners[bannerIndex])
                bannerIndex++
            }
        }

        while (bannerIndex < promoBanners.size) {
            feed += RecommendationFeedItem.Advertisement(promoBanners[bannerIndex])
            bannerIndex++
        }

        feed
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isOverlay) Color.Transparent else Color.Black)
            .onSizeChanged { size ->
                if (rootHeightPx != size.height) rootHeightPx = size.height
            }
            .onPreviewKeyEvent { keyEvent ->
                val nativeEvent = keyEvent.nativeKeyEvent
                val keyCode = nativeEvent.keyCode

                // Consume the matching key-up even if OK/BACK already ended move mode
                // on key-down, so that key release cannot launch the app or exit the screen.
                if (nativeEvent.action == KeyEvent.ACTION_UP && keyCode == moveModeConsumedKeyUp) {
                    moveModeConsumedKeyUp = KeyEvent.KEYCODE_UNKNOWN
                    return@onPreviewKeyEvent true
                }

                val isMoveModeKey = when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_BUTTON_A,
                    KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_ESCAPE -> true
                    else -> false
                }

                // Move mode is controlled directly with the TV remote. Each arrow
                // immediately swaps the focused app with its neighbour; OK finishes.
                val movingPackage = moveModePackage
                if (movingPackage != null && isMoveModeKey) {
                    if (nativeEvent.action == KeyEvent.ACTION_DOWN) {
                        moveModeConsumedKeyUp = keyCode
                        // One reposition per physical press. Holding an arrow must not skip
                        // over several cards before focus has reattached to the moved card.
                        if (nativeEvent.repeatCount == 0) when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> onMoveApp(
                                movingPackage, -1, moveModeIsGame, moveModeOriginSection ?: "apps"
                            )
                            KeyEvent.KEYCODE_DPAD_RIGHT -> onMoveApp(
                                movingPackage, 1, moveModeIsGame, moveModeOriginSection ?: "apps"
                            )
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                if (moveModeOriginSection == "apps") {
                                    onMoveApp(movingPackage, -normalizedMaxAppsPerRow, false, "apps")
                                }
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                if (moveModeOriginSection == "apps") {
                                    onMoveApp(movingPackage, normalizedMaxAppsPerRow, false, "apps")
                                }
                            }
                            KeyEvent.KEYCODE_DPAD_CENTER,
                            KeyEvent.KEYCODE_ENTER,
                            KeyEvent.KEYCODE_NUMPAD_ENTER,
                            KeyEvent.KEYCODE_BUTTON_A,
                            KeyEvent.KEYCODE_BACK,
                            KeyEvent.KEYCODE_ESCAPE -> {
                                moveModePackage = null
                                moveModeOriginSection = null
                                moveModeLockedSectionOffsets = null
                                moveModeLockedBackgroundOffsetPx = Float.NaN
                            }
                        }
                    }
                    return@onPreviewKeyEvent true
                }

                // While fast-scrolling, key repeats only move focus. Skip all state
                // bookkeeping for them: the repeat flood at ~30 events/sec otherwise
                // saturates the main thread on TV boxes and the launcher looks frozen
                // until the key is released.
                if (isFastScrolling &&
                    nativeEvent.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
                ) {
                    return@onPreviewKeyEvent false
                }

                if (nativeEvent.action == KeyEvent.ACTION_DOWN) {

                    // Use Android's native navigation effects, like the TV launcher.
                    // Play only on the initial key-down, not on long-press repeats.
                    if (keyEvent.nativeKeyEvent.repeatCount == 0) {
                        val navigationSound = when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> SoundEffectConstants.NAVIGATION_LEFT
                            KeyEvent.KEYCODE_DPAD_RIGHT -> SoundEffectConstants.NAVIGATION_RIGHT
                            KeyEvent.KEYCODE_DPAD_UP -> SoundEffectConstants.NAVIGATION_UP
                            KeyEvent.KEYCODE_DPAD_DOWN -> SoundEffectConstants.NAVIGATION_DOWN
                            else -> null
                        }
                        navigationSound?.let {
                            val now = android.os.SystemClock.elapsedRealtime()

                            if (
                                tickSoundLoaded &&
                                tickSoundId != 0 &&
                                now - lastNavigationSoundTime >= 100L
                            ) {
                                lastNavigationSoundTime = now

                                navigationSoundPool.play(
                                    tickSoundId,
                                    1.0f,
                                    1.0f,
                                    1,
                                    0,
                                    1.0f
                                )
                            }
                        }
                    }

                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        val now = System.currentTimeMillis()
                        fastScrollResetJob?.cancel()
                        if (!isHoldingLeftRight) {
                            if (lastHorizontalDownTime != 0L && now - lastHorizontalDownTime < 240L) {
                                isFastScrolling = true
                            }
                            isHoldingLeftRight = true
                            leftRightPressStartTime = now
                        } else if (keyEvent.nativeKeyEvent.repeatCount > 0 || now - leftRightPressStartTime > 240L) {
                            isFastScrolling = true
                        }
                        lastHorizontalDownTime = now
                    }
                } else if (keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_UP) {
                    val keyCode = keyEvent.nativeKeyEvent.keyCode
                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        isHoldingLeftRight = false
                        leftRightPressStartTime = 0L
                        fastScrollResetJob?.cancel()
                        fastScrollResetJob = inputScope.launch {
                            delay(220L)
                            isFastScrolling = false
                        }
                    }
                }
                false
            }
    ) {
        if (!isOverlay) {
            LauncherBackground(
                backgroundUri = currentBgUri,
                offsetY = { bgOffsetY }
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = if (moveModePackage != null) {
                        moveModeLockedContentOffsetPx
                    } else {
                        contentOffset.value
                    }
                }
        ) {
            providerGroups.forEachIndexed { groupIndex, group ->
                val rowTop = providerRowPositions[group.packageName]
                    ?: return@forEachIndexed

                val channelRequesters =
                    providerFocusRequesters[group.packageName].orEmpty()

                val upRequesters = if (groupIndex > 0) {
                    providerFocusRequesters[
                        providerGroups[groupIndex - 1].packageName
                    ].orEmpty()
                } else {
                    inputFocusRequesters
                }

                val downRequesters = if (groupIndex < providerGroups.lastIndex) {
                    providerFocusRequesters[
                        providerGroups[groupIndex + 1].packageName
                    ].orEmpty()
                } else {
                    gameFocusRequesters
                }

                key(group.packageName) {
                    ProviderLogoRow(
                        group = group,
                        onChannelClick = onProgramClick,
                        isFastScrolling = isFastScrolling,
                        channelFocusRequesters = channelRequesters,
                        upFocusRequesters = upRequesters,
                        downFocusRequesters = downRequesters,
                        onChannelFocus = { channelIndex ->
                            focusedProviderPackage = group.packageName

                            lastFocusedProviderIndices =
                                lastFocusedProviderIndices +
                                        (group.packageName to channelIndex)

                            activeRowTitle = group.title
                        },
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset {
                                IntOffset(0, rowTop.roundToInt())
                            }
                            .graphicsLayer {
                                translationY = compactDelta(group.packageName)
                            }
                            .fillMaxWidth()
                            .height(providerRowHeight)
                    )
                }
            }
            val voiceHints = remember {
                context.resources
                    .getStringArray(R.array.search_orb_text_to_show)
                    .toList()
            }

            // ВЕРХНЯЯ ПАНЕЛЬ
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 48.dp, vertical = 28.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(49.dp)
                        .offset(x = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    // Мягкая тень под кнопкой, смещённая вниз-влево
                    Box(
                        modifier = Modifier
                            .offset(x = (-3).dp, y = 3.dp)
                            .size(30.dp)
                            .shadow(
                                elevation = 30.dp,
                                shape = CircleShape,
                                clip = false
                            )
                            .background(
                                color = Color.Black.copy(alpha = 0.45f),
                                shape = CircleShape
                            )
                    )

                    Surface(
                        onClick = {
                            try {
                                val intent = Intent(Intent.ACTION_VOICE_COMMAND).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                try {
                                    val intent = Intent("android.intent.action.ASSIST").apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (ex: Exception) {
                                    Toast.makeText(
                                        context,
                                        "Голосовой поиск недоступен",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        },
                        shape = ClickableSurfaceDefaults.shape(shape = CircleShape),
                        colors = ClickableSurfaceDefaults.colors(
                            containerColor = Color.Transparent,
                            focusedContainerColor = Color(0x44FFFFFF)
                        ),
                        modifier = Modifier
                            .fillMaxSize()
                            .onFocusChanged {
                                if (it.isFocused) {
                                    focusedRowIndex = -1
                                    activeRowTitle = null
                                }
                            }
                    ) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.ic_microphone),
                                contentDescription = "Поиск",
                                modifier = Modifier
                                    .size(49.dp)
                                    .clip(CircleShape)
                            )
                        }
                    }
                }
                if (voiceHints.isNotEmpty()) {
                    VoiceHintText(hints = voiceHints)
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Surface(
                        onClick = { focusManager.clearFocus(force = true); onOpenSettings() },
                        shape = ClickableSurfaceDefaults.shape(shape = CircleShape),
                        colors = ClickableSurfaceDefaults.colors(
                            containerColor = Color.Transparent,
                            focusedContainerColor = Color(0x22FFFFFF)
                        ),
                        modifier = Modifier
                            .size(50.dp)
                            .onFocusChanged {
                                if (it.isFocused) {
                                    focusedRowIndex = -1
                                    activeRowTitle = null
                                }
                            }
                    ) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Image(
                                painter = painterResource(id = R.drawable.ic_settings),
                                contentDescription = "Настройки",
                                modifier = Modifier.size(32.dp),
                                contentScale = ContentScale.Fit
                            )
                        }
                    }
                    LauncherClock()
                }
            }

            // РЕКОМЕНДАЦИИ И ЯКОРЬ ПРИЛОЖЕНИЙ
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset {
                        IntOffset(x = 0, y = recommendationsTopPx.roundToInt())
                    }
                    .fillMaxWidth()
                    .wrapContentHeight()
                    .zIndex(100f),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (showRecommendations) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(recommendationsAreaHeight)
                            .onFocusChanged {
                                if (it.hasFocus) {
                                    recommendationsRowIndex?.let { idx -> focusedRowIndex = idx }
                                    activeRowTitle = null
                                }
                            }
                            .graphicsLayer {
                                // Separation и outgoing-анимация — один слой, не два:
                                // каждый graphicsLayer это полный композитинг секции.
                                translationY = recommendationsSeparationState.value.toPx() +
                                        if (outgoingSectionId == "recommendations") {
                                            outgoingSectionOffset.value
                                        } else 0f
                                if (outgoingSectionId == "recommendations") {
                                    alpha = outgoingSectionAlpha.value
                                }
                            }
                            .zIndex(if (recommendationsRowIndex != null && visualFocusedRowIndex == recommendationsRowIndex) 5f else 1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .graphicsLayer {
                                    alpha = recommendationsRowAlpha
                                    scaleX = recommendationsRowScale
                                    scaleY = recommendationsRowScale
                                    transformOrigin = TransformOrigin(0.5f, 0.5f)
                                    // Прозрачность применяется к каждой карточке отдельно,
                                    // без промежуточного буфера на весь ряд.
                                    compositingStrategy = CompositingStrategy.ModulateAlpha
                                }
                                .zIndex(if (recommendationsRowIndex != null && visualFocusedRowIndex == recommendationsRowIndex) 5f else 1f)
                        ) {
                            if (!isRecommendationsLoading) {
                                val alphaAnimated by animateFloatAsState(
                                    targetValue = 1f,
                                    animationSpec = tween(
                                        durationMillis = 600,
                                        easing = FastOutSlowInEasing
                                    ),
                                    label = "BannersFadeIn"
                                )

                                LazyRow(
                                    state = recommendationsListState,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    contentPadding = PaddingValues(horizontal = 48.dp, vertical = 10.dp),
                                    modifier = Modifier
                                        .focusRestorer()
                                        .fillMaxWidth()
                                        .wrapContentHeight()
                                        .graphicsLayer { alpha = alphaAnimated }
                                ) {
                                    items(
                                        items = recommendationFeedItems,
                                        key = { feedItem -> feedItem.stableKey },
                                        contentType = { feedItem ->
                                            when (feedItem) {
                                                is RecommendationFeedItem.Program -> "program_card"
                                                is RecommendationFeedItem.Advertisement -> "recommendation_card"
                                            }
                                        }
                                    ) { feedItem ->
                                        when (feedItem) {
                                            is RecommendationFeedItem.Program -> {
                                                val program = feedItem.program
                                                var isCardFocused by remember {
                                                    mutableStateOf(false)
                                                }

                                                Box(
                                                    modifier = Modifier
                                                        .zIndex(
                                                            if (isCardFocused && !isFastScrolling) 100f else 1f
                                                        )
                                                        .onFocusChanged {
                                                            isCardFocused = it.isFocused
                                                        }
                                                ) {
                                                    LeanbackCard(
                                                        program = program,
                                                        onProgramClick = onProgramClick,
                                                        isFastScrolling = isFastScrolling
                                                    )
                                                }
                                            }

                                            is RecommendationFeedItem.Advertisement -> {
                                                LeanbackPromoCard(
                                                    banner = feedItem.banner,
                                                    isFastScrolling = isFastScrolling,
                                                    onClick = { feedItem.banner.onClick() }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(appsAnchorHeight)
                )
            }

            // ОТДЕЛЬНЫЙ РЯД ИЗБРАННОГО. Избранные приложения также остаются
            // в полном списке приложений; этот ряд даёт быстрые закреплённые ярлыки.
            if (rootHeightPx > 0 && hasFavoritesSection) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(85.dp)
                        .offset {
                            IntOffset(x = 0, y = favoritesRowTopPx.roundToInt())
                        }
                        .graphicsLayer {
                            translationY = favoritesSeparationState.value.toPx() +
                                    compactDelta("favorites") +
                                    if (outgoingSectionId == "favorites") {
                                        outgoingSectionOffset.value
                                    } else 0f
                            if (outgoingSectionId == "favorites") {
                                alpha = outgoingSectionAlpha.value
                            }
                        }
                        .onFocusChanged { focusState ->
                            if (focusState.hasFocus) {
                                focusedRowIndex = favoritesRowIndex
                                activeRowTitle = "Избранное"
                            }
                        }
                        .zIndex(if (visualFocusedRowIndex == favoritesRowIndex) 5f else 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = favoritesRowAlpha * favoritesRowEntranceAlpha
                                scaleX = favoritesRowScale
                                scaleY = favoritesRowScale
                                transformOrigin = TransformOrigin(0.5f, 0.5f)
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            }
                            .zIndex(if (visualFocusedRowIndex == favoritesRowIndex) 5f else 1f)
                    ) {
                        val favoriteGamePackageNames = remember(games) {
                            games.mapTo(HashSet()) { it.packageName }
                        }

                        Row(
                            modifier = Modifier
                                .focusRestorer()
                                .fillMaxWidth()
                                .height(85.dp)
                                .horizontalScroll(favoritesHorizontalScrollState)
                                .padding(horizontal = 48.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            favoriteRowApps.forEachIndexed { favoriteIndex, favoriteApp ->
                                key(favoriteApp.packageName) {
                                    val isGameFavorite =
                                        favoriteApp.packageName in favoriteGamePackageNames
                                    val upRequester = sectionNeighborRequester(
                                        "favorites", moveUp = true, preferredIndex = favoriteIndex
                                    )
                                    val downRequester = sectionNeighborRequester(
                                        "favorites", moveUp = false, preferredIndex = favoriteIndex
                                    )
                                    AppCard(
                                        painter = appIconPainter(favoriteApp),
                                        onClick = {
                                            hostView.playSoundEffect(SoundEffectConstants.CLICK)
                                            onAppClick(favoriteApp.packageName)
                                        },
                                        onLongClick = {
                                            selectedAppForMenu = favoriteApp
                                            selectedAppIsGame = isGameFavorite
                                            selectedAppOriginSection = "favorites"
                                        },
                                        isFastScrolling = isFastScrolling,
                                        isMoveMode = moveModePackage == favoriteApp.packageName &&
                                                moveModeOriginSection == "favorites",
                                        onFocus = {
                                            focusedProviderPackage = null
                                            focusedRowIndex = favoritesRowIndex
                                            focusedAppColumnIndex = favoriteIndex
                                            lastFocusedFavoriteIndex = favoriteIndex
                                            activeRowTitle = "Избранное"
                                        },
                                        modifier = Modifier
                                            .focusRequester(favoriteFocusRequesters[favoriteIndex])
                                            .focusProperties {
                                                if (upRequester != null) up = upRequester
                                                if (downRequester != null) down = downRequester
                                            }
                                            .size(width = 130.dp, height = 74.dp)
                                    )
                                }
                            }
                        }
                        val favoritesTitleAlpha by animateFloatAsState(
                            targetValue = if (!hideLowerSectionTitles && titleSectionId == "favorites") 1f else 0f,
                            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                            label = "FavoritesTitleAlpha"
                        )
                        Text(
                            text = stringResource(R.string.section_favorites),
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .offset(y = (-30).dp)
                                .padding(start = 48.dp)
                                .zIndex(200f)
                                .graphicsLayer { alpha = favoritesTitleAlpha }
                        )
                    }
                }
            }

            // РЯДЫ ПРИЛОЖЕНИЙ (БЕЗ ВИРТУАЛИЗАЦИИ, СО ВСЕМИ ЖИВЫМИ ФОКУС-РЕКВЕСТЕРАМИ)
            if (rootHeightPx > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(appSectionHeight)
                        .offset {
                            IntOffset(x = 0, y = appsRowTopPx.roundToInt())
                        }
                        .graphicsLayer {
                            translationY = appsSeparationState.value.toPx() +
                                    compactDelta("apps") +
                                    if (outgoingSectionId == "apps") {
                                        outgoingSectionOffset.value
                                    } else 0f
                            if (outgoingSectionId == "apps") {
                                alpha = outgoingSectionAlpha.value
                            }
                        }
                        .graphicsLayer {
                            alpha = appsRowAlpha
                            scaleX = appsRowScale
                            scaleY = appsRowScale
                            transformOrigin = TransformOrigin(0.5f, 0.5f)
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        }
                        .zIndex(if (isAppsSectionActive) 5f else 1f)
                ) {
                    // Заменяем LazyRow на обычный Row с horizontalScroll, чтобы ни одна колонка не удалялась из памяти
                    LazyRow(
                        state = appsHorizontalListState,
                        modifier = Modifier
                            .focusRestorer()
                            .fillMaxWidth()
                            .height(appSectionHeight),
                        contentPadding = PaddingValues(horizontal = 55.dp),
                        horizontalArrangement = Arrangement.spacedBy(appCardHorizontalGap)
                    ) {
                        items(
                            count = normalizedMaxAppsPerRow,
                            key = { slotIndex -> "apps-column-$slotIndex" },
                            contentType = { "apps-column" }
                        ) { slotIndex ->
                            Column(
                                modifier = Modifier
                                    .zIndex(
                                        if (
                                            isAppsSectionActive &&
                                            focusedAppColumnIndex == slotIndex
                                        ) 10f else 0f
                                    )
                                    .width(appCardWidth)
                                    .height(appSectionHeight),
                                verticalArrangement = Arrangement.spacedBy(appCardVerticalGap)
                            ) {
                                for (rowOffset in appRows.indices) {
                                    val rowApps = appRows[rowOffset]
                                    val app = rowApps.getOrNull(slotIndex)

                                    key(app?.packageName ?: "empty_app_row_${rowOffset}_$slotIndex") {
                                        Box(
                                            modifier = Modifier
                                                .width(appCardWidth)
                                                .height(appRowHeight)
                                        ) {
                                            if (app != null && app.icon != null) {
                                                // Лямбды кешируются, чтобы карточки сетки
                                                // пропускались рекомпозицией при навигации.
                                                val onGridAppClick = remember(app) {
                                                    {
                                                        hostView.playSoundEffect(SoundEffectConstants.CLICK)
                                                        onAppClick(app.packageName)
                                                    }
                                                }
                                                val onGridAppLongClick = remember(app) {
                                                    {
                                                        selectedAppForMenu = app
                                                        selectedAppIsGame = false
                                                        selectedAppOriginSection = "apps"
                                                    }
                                                }
                                                val onGridAppFocus = remember(app, rowOffset, slotIndex, appsRowIndex) {
                                                    {
                                                        focusedProviderPackage = null
                                                        focusedRowIndex = appsRowIndex + rowOffset
                                                        focusedAppColumnIndex = slotIndex
                                                        lastFocusedAppsRowOffset = rowOffset
                                                        lastFocusedAppsColumn = slotIndex
                                                        activeRowTitle = "Приложения"
                                                    }
                                                }
                                                AppCard(
                                                    painter = appIconPainter(app),
                                                    onClick = onGridAppClick,
                                                    onLongClick = onGridAppLongClick,
                                                    isFastScrolling = isFastScrolling,
                                                    isMoveMode = moveModePackage == app.packageName &&
                                                            moveModeOriginSection == "apps",
                                                    onFocus = onGridAppFocus,
                                                    modifier = gridCardModifiers.getOrNull(rowOffset)
                                                        ?.getOrNull(slotIndex)
                                                        ?: Modifier.size(appCardWidth, appCardHeight)
                                                )
                                            } else {
                                                Spacer(modifier = Modifier.size(width = appCardWidth, height = appCardHeight))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val appsTitleAlpha by animateFloatAsState(
                        targetValue = if (!hideLowerSectionTitles && titleSectionId == "apps") 1f else 0f,
                        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                        label = "AppsTitleAlpha"
                    )
                    Text(
                        text = stringResource(R.string.section_apps),
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset(y = (-30).dp)
                            .padding(start = 48.dp)
                            .zIndex(200f)
                            .graphicsLayer { alpha = appsTitleAlpha }
                    )
                }
            }

            // РЯД ВХОДОВ HDMI / AV — отображаем только входы, найденные системой.
            if (hasInputsSection && rootHeightPx > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(85.dp)
                        .offset {
                            IntOffset(x = 0, y = inputsRowTopPx.roundToInt())
                        }
                        .graphicsLayer {
                            translationY = inputsSeparationState.value.toPx() +
                                    compactDelta("inputs") +
                                    if (outgoingSectionId == "inputs") {
                                        outgoingSectionOffset.value
                                    } else 0f
                            if (outgoingSectionId == "inputs") {
                                alpha = outgoingSectionAlpha.value
                            }
                        }
                        .onFocusChanged { focusState ->
                            if (focusState.hasFocus) {
                                focusedRowIndex = inputsRowIndex
                                activeRowTitle = "Входы"
                            }
                        }
                        .zIndex(if (visualFocusedRowIndex == inputsRowIndex) 5f else 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = inputsRowAlpha
                                scaleX = inputsRowScale
                                scaleY = inputsRowScale
                                transformOrigin = TransformOrigin(0.5f, 0.5f)
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            }
                            .zIndex(if (visualFocusedRowIndex == inputsRowIndex) 5f else 1f)
                    ) {
                        LazyRow(
                            state = inputsListState,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            contentPadding = PaddingValues(start = 48.dp + inputsRowShift, end = 48.dp),
                            modifier = Modifier
                                .focusRestorer()
                                .fillMaxWidth()
                                .height(85.dp)
                        ) {
                            itemsIndexed(
                                items = tvInputs,
                                key = { index: Int, input: TvInputItem -> "input_${input.id}" },
                                contentType = { index: Int, item: TvInputItem -> "input_card" }
                            ) { inputIndex, input ->
                                val upRequester = sectionNeighborRequester("inputs", moveUp = true, preferredIndex = inputIndex)
                                val downRequester = sectionNeighborRequester("inputs", moveUp = false, preferredIndex = inputIndex)

                                InputCard(
                                    input = input,
                                    onClick = {
                                        val launchIntent = input.intent
                                        if (launchIntent != null) {
                                            if (inputSwitchSoundEnabled && sourceSwitchSoundLoaded) {
                                                navigationSoundPool.play(
                                                    sourceSwitchSoundId,
                                                    1f, 1f, 1, 0, 1f
                                                )
                                            }
                                            runCatching { context.startActivity(launchIntent) }
                                                .onFailure { error ->
                                                    Log.w("TvInput", "Не удалось открыть вход ${input.label}", error)
                                                    Toast.makeText(
                                                        context,
                                                        context.getString(
                                                            R.string.input_open_failed,
                                                            input.label
                                                        ),
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                        } else {
                                            Toast.makeText(
                                                context,
                                                context.getString(
                                                    R.string.input_switch_unavailable,
                                                    input.label
                                                ),
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    },
                                    onFocus = {
                                        focusedProviderPackage = null
                                        focusedRowIndex = inputsRowIndex
                                        lastFocusedInputIndex = inputIndex
                                        activeRowTitle = "Входы"
                                    },
                                    modifier = Modifier
                                        .focusRequester(inputFocusRequesters[inputIndex])
                                        .focusProperties {
                                            if (upRequester != null) up = upRequester
                                            if (downRequester != null) {
                                                down = downRequester
                                            }
                                        }
                                        .size(width = 130.dp, height = 74.dp)
                                )
                            }
                        }

                        val inputsTitleAlpha by animateFloatAsState(
                            targetValue = if (!hideLowerSectionTitles && titleSectionId == "inputs") 1f else 0f,
                            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                            label = "InputsTitleAlpha"
                        )
                        Text(
                            text = stringResource(R.string.section_inputs),
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .offset(y = (-30).dp)
                                .padding(start = 48.dp)
                                .zIndex(200f)
                                .graphicsLayer { alpha = inputsTitleAlpha }
                        )
                    }
                }
            }

            // РЯД ИГР
            if (games.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(85.dp)
                        .offset {
                            IntOffset(x = 0, y = gamesRowTopPx.roundToInt())
                        }
                        .graphicsLayer {
                            translationY = gamesSeparationState.value.toPx() +
                                    compactDelta("games") +
                                    if (outgoingSectionId == "games") {
                                        outgoingSectionOffset.value
                                    } else 0f
                            if (outgoingSectionId == "games") {
                                alpha = outgoingSectionAlpha.value
                            }
                        }
                        .onFocusChanged { focusState ->
                            if (focusState.hasFocus) {
                                focusedRowIndex = gamesRowIndex
                                activeRowTitle = "Игры"
                            }
                        }
                        .zIndex(if (visualFocusedRowIndex == gamesRowIndex) 5f else 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = gamesRowAlpha
                                scaleX = gamesRowScale
                                scaleY = gamesRowScale
                                transformOrigin = TransformOrigin(0.5f, 0.5f)
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            }
                            .zIndex(if (visualFocusedRowIndex == gamesRowIndex) 5f else 1f)
                    ) {
                        LazyRow(
                            state = gamesListState,
                            horizontalArrangement = Arrangement.spacedBy(8.dp / gamesRowScale),
                            contentPadding = PaddingValues(horizontal = 48.dp),
                            modifier = Modifier
                                .focusRestorer()
                                .fillMaxWidth()
                                .height(85.dp)
                        ) {
                            itemsIndexed(
                                items = games,
                                key = { index: Int, app: TvAppInfo -> "game_${app.packageName}" },
                                contentType = { index: Int, app: TvAppInfo -> "game_card" }
                            ) { gameIndex, game ->
                                if (game.icon != null) {
                                    val upRequester = sectionNeighborRequester("games", moveUp = true, preferredIndex = gameIndex)
                                    val downRequester = sectionNeighborRequester("games", moveUp = false, preferredIndex = gameIndex)

                                    AppCard(
                                        painter = appIconPainter(game),
                                        onClick = {
                                            hostView.playSoundEffect(SoundEffectConstants.CLICK)
                                            onAppClick(game.packageName)
                                        },
                                        onLongClick = {
                                            selectedAppForMenu = game
                                            selectedAppIsGame = true
                                            selectedAppOriginSection = "games"
                                        },
                                        isFastScrolling = isFastScrolling,
                                        isMoveMode = moveModePackage == game.packageName &&
                                                moveModeOriginSection == "games",
                                        onFocus = {
                                            focusedProviderPackage = null
                                            focusedRowIndex = gamesRowIndex
                                            lastFocusedGameIndex = gameIndex
                                            activeRowTitle = "Игры"
                                        },
                                        modifier = Modifier
                                            .focusRequester(gameFocusRequesters[gameIndex])
                                            .focusProperties {
                                                if (upRequester != null) up = upRequester
                                                if (downRequester != null) {
                                                    down = downRequester
                                                }
                                            }
                                            .size(width = 130.dp, height = 74.dp)
                                    )
                                }
                            }
                        }
                        val gamesTitleAlpha by animateFloatAsState(
                            targetValue = if (!hideLowerSectionTitles && titleSectionId == "games") 1f else 0f,
                            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                            label = "GamesTitleAlpha"
                        )
                        Text(
                            text = stringResource(R.string.section_games),
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .offset(y = (-30).dp)
                                .padding(start = 48.dp)
                                .zIndex(200f)
                                .graphicsLayer { alpha = gamesTitleAlpha }
                        )
                    }
                }
            }
        }

        // Fixed on-screen hint for remote-controlled visual reordering.
        if (moveModePackage != null) {
            val movingAppName = (apps + games).firstOrNull {
                it.packageName == moveModePackage
            }?.name ?: "Приложение"
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 24.dp)
                    .zIndex(1000f)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xE6222222))
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = stringResource(
                            R.string.move_app_title,
                            movingAppName
                        ),
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (moveModeOriginSection == "apps") {
                            "← → переместить · ↑ ↓ между строками · OK завершить · Назад выйти"
                        } else {
                            "← → переместить · OK завершить · Назад выйти"
                        },
                        color = Color(0xFFCCCCCC),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // МЕНЮ ПРИЛОЖЕНИЯ ПО ДОЛГОМУ НАЖАТИЮ
        selectedAppForMenu?.let { app ->
            val selectedIsFavorite = app.packageName in favoritePackages

            Dialog(onDismissRequest = { selectedAppForMenu = null }) {
                Box(
                    modifier = Modifier
                        .width(320.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF252525))
                        .padding(20.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 560.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.Start
                    ) {
                        Text(
                            text = app.name,
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        Spacer(modifier = Modifier.height(2.dp))

                        Surface(
                            onClick = {
                                favoriteFocusRestorePackage = app.packageName
                                // When adding a favorite, move focus to its new tile in the
                                // Favorites row. That row occupies the former Apps anchor,
                                // so the launcher does not scroll vertically just because
                                // the extra row was inserted. When removing one, restore the
                                // card to its original Apps/Games section as before.
                                favoriteFocusRestoreSection = if (!selectedIsFavorite) {
                                    "favorites"
                                } else {
                                    when (selectedAppOriginSection) {
                                        "favorites" -> if (selectedAppIsGame) "games" else "apps"
                                        else -> selectedAppOriginSection
                                    }
                                }
                                onToggleFavorite(app.packageName)
                                selectedAppForMenu = null
                            },
                            shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(8.dp)),
                            colors = ClickableSurfaceDefaults.colors(
                                containerColor = Color(0x11FFFFFF),
                                focusedContainerColor = Color(0x33FFFFFF)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                        ) {
                            Box(
                                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                Text(
                                    text = if (selectedIsFavorite) stringResource(R.string.favorite_add) else stringResource(R.string.favorite_remove),
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Light
                                )
                            }
                        }

                        Surface(
                            onClick = {
                                // Snapshot all independently animated positions before entering move mode.
                                // This keeps the content, section gaps, and wallpaper stationary while
                                // focus follows the reordered card. Existing animations resume on exit.
                                moveModeLockedContentOffsetPx = contentOffset.value
                                moveModeStartFocusedRowIndex = focusedRowIndex
                                moveModeLockedSectionOffsets = mapOf<String, Dp>(
                                    "recommendations" to recommendationsSeparationState.value,
                                    "favorites" to favoritesSeparationState.value,
                                    "apps" to appsSeparationState.value,
                                    "inputs" to inputsSeparationState.value,
                                    "games" to gamesSeparationState.value
                                )
                                moveModeLockedBackgroundOffsetPx = bgOffsetY
                                moveModePackage = app.packageName
                                moveModeIsGame = selectedAppIsGame
                                moveModeOriginSection = selectedAppOriginSection
                                selectedAppForMenu = null
                            },
                            shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(8.dp)),
                            colors = ClickableSurfaceDefaults.colors(
                                containerColor = Color(0x11FFFFFF),
                                focusedContainerColor = Color(0x33FFFFFF)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                        ) {
                            Box(
                                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                Text(
                                    text = stringResource(R.string.move_with_remote),
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Light
                                )
                            }
                        }

                        Surface(
                            onClick = {
                                try {
                                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                        data = Uri.fromParts("package", app.packageName, null)
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (e: Exception) {}
                                selectedAppForMenu = null
                            },
                            shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(8.dp)),
                            colors = ClickableSurfaceDefaults.colors(
                                containerColor = Color(0x22FFFFFF),
                                focusedContainerColor = Color(0x55FFFFFF)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                        ) {
                            Box(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                                Text(text = "О приложении", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Light)
                            }
                        }

                        Surface(
                            onClick = {
                                try {
                                    val intent = Intent(Intent.ACTION_DELETE).apply {
                                        data = Uri.fromParts("package", app.packageName, null)
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (e: Exception) {}
                                selectedAppForMenu = null
                            },
                            shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(8.dp)),
                            colors = ClickableSurfaceDefaults.colors(
                                containerColor = Color(0x33FF5252),
                                focusedContainerColor = Color(0x66FF5252)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                        ) {
                            Box(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                                Text(text = "Удалить", color = Color(0xFFFF8A80), fontSize = 14.sp, fontWeight = FontWeight.Normal)
                            }
                        }

                        Surface(
                            onClick = { selectedAppForMenu = null },
                            shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(8.dp)),
                            colors = ClickableSurfaceDefaults.colors(
                                containerColor = Color(0x11FFFFFF),
                                focusedContainerColor = Color(0x33FFFFFF)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                        ) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(text = "Отмена", color = Color(0xFFAAAAAA), fontSize = 14.sp, fontWeight = FontWeight.Light)
                            }
                        }
                    }
                }
            }
        }
        val hasRecommendations = recommendationFeedItems.isNotEmpty()

        if (showRecommendations &&
            (isRecommendationsLoading || !hasRecommendations)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        translationY = if (moveModePackage != null) {
                            moveModeLockedContentOffsetPx
                        } else {
                            contentOffset.value
                        }
                    }
                    .zIndex(1000f),
                contentAlignment = Alignment.Center
            ) {
                LoadingBanner(
                    modifier = Modifier.fillMaxSize(),
                    hasRecommendations = hasRecommendations,
                    isLoading = isRecommendationsLoading
                )
            }
        }
    }
}
