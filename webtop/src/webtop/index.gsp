<!DOCTYPE html>
<html>

<head>
	<meta charset="utf-8">
	<meta name="viewport" content="width=device-width, height=device-height, initial-scale=1.0, user-scalable=no">
	<link rel="icon" href="./assets/icons/favicon.ico">
	<link rel="apple-touch-icon" href="./assets/icons/webclip.png">
	<title>Webtop</title>

	<!-- Bootstrap Icons (bundled locally; see rollup.config.js) -->
	<link rel="stylesheet" href="./vendor/bootstrap-icons/bootstrap-icons.min.css?v=__BUILD_VERSION__">

	<!-- Default CSS -->
	<link href="./assets/css/style.css?v=__BUILD_VERSION__" rel="stylesheet" />
</head>

<body>
	<div id="webtop" style="display: none;" @mounted="onMounted" @unmount="onUnmount">
		<!-- Desktop -->
		<div v-if="isReady" id="desktop">
			<header id="menubar">
				<div class="icon-block position-relative">
					<div class="absolute-0 d-flex justify-content-center align-items-center c-pointer menu-on-hover" @click="toggleMenu">
						<span class="logo"><!-- logo --></span>
					</div>
				</div>
				<div class="active-app-name px-2" v-if="activeAppName">{{activeAppName}}</div>
				<div class="flex-grow-1 d-flex justify-content-center align-items-center"><!-- spacer --></div>
				<div class="mx-2 px-2 d-flex justify-content-center align-items-center c-pointer menu-on-hover" :title="t('webtop.workspace.switch')" @click="openWorkspaceMenu(event)">
					<i class="bi bi-hdd-stack"></i><span class="text ms-2">{{workspaceName}}</span><i class="bi bi-chevron-down ms-1 fs-small"></i>
				</div>
				<div class="mx-4 d-flex justify-content-center align-items-center">
					<span class="user-avatar" :style="{backgroundImage: avatarURL}"><!-- avatar --></span><span class="text ms-2">{{username}}</span>
				</div>
				<!-- Notices: the bell counts what has not been looked at and is the
				     only way to open the notification center. -->
				<div class="notification-bell px-2 d-flex justify-content-center align-items-center c-pointer menu-on-hover"
					:class="{ open: notificationCenterOpen }"
					:title="t('webtop.notifications.title')" @click="toggleNotificationCenter">
					<i class="bi" :class="unreadNotificationCount > 0 ? 'bi-bell-fill' : 'bi-bell'"></i>
					<span class="notification-badge" v-if="unreadNotificationCount > 0">{{ unreadNotificationCount > 9 ? '9+' : unreadNotificationCount }}</span>
				</div>
				<div class="me-3 px-2 d-flex justify-content-center align-items-center">
					<span class="text">{{displayTime}}</span><span class="text ms-3">{{displayDate}}</span>
				</div>
			</header>
			<div id="menu-overlay" v-if="isMenuOpen" @click="toggleMenu"></div>
			<nav id="side-menu" :class="{open: isMenuOpen}">
				<div class="side-menu-apps" ref="sideMenuApps">
					<div v-for="app in sortedApps" :key="app.identifier" class="position-relative">
						<div class="ps-3 d-flex justify-content-between align-items-stretch c-pointer menu-on-hover">
							<div class="d-flex justify-content-start align-items-center flex-grow-1 pe-1 py-2 overflow-hidden" @click="openApp(app)">
								<div class="icon-block">
									<img class="shadow-sm" :src="iconURL(app)">
								</div>
								<div class="app-name pe-1 text-truncate">{{ appTitle(app) }}</div>
							</div>
							<div class="icon-block show-on-hover menu-on-hover" @click="selectApp(app)"><i class="bi bi-chevron-right fs-small"></i></div>
						</div>
					</div>
					<div v-for="group in orderedStartMenuGroups()" :key="group.id" class="side-menu-category">
						<div class="side-menu-category-header d-flex justify-content-start align-items-center c-pointer menu-on-hover py-1" @click="toggleCategory(group.id)">
							<div class="icon-block">
								<i class="bi" :class="isCategoryCollapsed(group.id) ? 'bi-chevron-right' : 'bi-chevron-down'"></i>
							</div>
							<div class="category-label pe-1 text-truncate flex-grow-1">{{ categoryLabel(group.id) }}</div>
						</div>
						<div v-show="!isCategoryCollapsed(group.id)">
							<div v-for="app in group.apps" :key="app.identifier" class="position-relative">
								<div class="ps-3 d-flex justify-content-between align-items-stretch c-pointer menu-on-hover">
									<div class="d-flex justify-content-start align-items-center flex-grow-1 pe-1 py-2 overflow-hidden" @click="openApp(app)">
										<div class="icon-block">
											<img class="shadow-sm" :src="iconURL(app)">
										</div>
										<div class="app-name pe-1 text-truncate">{{ appTitle(app) }}</div>
									</div>
									<div class="icon-block show-on-hover menu-on-hover" @click="selectApp(app)"><i class="bi bi-chevron-right fs-small"></i></div>
								</div>
							</div>
						</div>
					</div>
				</div>
				<div class="divider"></div>
				<div class="side-menu-footer">
					<div class="ps-3 d-flex justify-content-start align-items-center c-pointer menu-on-hover py-2" @click="showSaveSessionDialog(false)">
						<div class="icon-block"><i class="bi bi-floppy"></i></div>
						<div class="menu-text pe-1 text-truncate">{{ t('webtop.menu.saveSession') }}</div>
					</div>
					<div class="ps-3 d-flex justify-content-start align-items-center c-pointer menu-on-hover py-2" @click="showRestoreSessionDialog">
						<div class="icon-block"><i class="bi bi-clock-history"></i></div>
						<div class="menu-text pe-1 text-truncate">{{ t('webtop.menu.restoreSession') }}</div>
					</div>
					<div class="ps-3 d-flex justify-content-start align-items-center c-pointer menu-on-hover py-2" @click="showSaveSessionDialog(true)">
						<div class="icon-block"><i class="bi bi-door-open"></i></div>
						<div class="menu-text pe-1 text-truncate">{{ t('webtop.menu.saveSessionAndSignOut') }}</div>
					</div>
					<div class="ps-3 d-flex justify-content-start align-items-center c-pointer menu-on-hover py-2" @click="signOut">
						<div class="icon-block"><i class="bi bi-box-arrow-left"></i></div>
						<div class="menu-text pe-1 text-truncate">{{ t('webtop.menu.signOut') }}</div>
					</div>
				</div>
			</nav>
			<main id="desktop-area" ref="desktopArea"
				@dragover="onDesktopAreaDragOver" @drop="onDesktopAreaDrop"
				@mousedown="onDesktopAreaMouseDown" @contextmenu="onDesktopAreaContextMenu">
				<wt-desktop-icons :enabled="hasDesktopFolder" :desktopPath="desktopFolderPath"
					:selectedIds="desktopSelectedIds" :dragOverItemID="desktopDragOverItemID"
					:blockedCells="widgetBlockedCells"></wt-desktop-icons>
				<div v-if="desktopDragSelection.active" class="desktop-selection-rect" :style="desktopSelectionStyle"></div>
				<!-- Desktop widgets. Not a stacking context: each placement's
				     z-index puts it in its layer's band, below (desktop) or above
				     (pinned) #window-layer. See components/wt-widget.ts. -->
				<div class="desktop-widgets">
					<!-- Where a widget on the grid will land while it is moved or
					     resized; before the widgets, so the one moving covers it. -->
					<div v-if="widgetCellTarget" class="widget-cell-target" :style="widgetCellTargetStyle"></div>
					<wt-widget v-for="placement in visibleWidgetPlacements" :key="placement.id" :placement="placement"
						:z="widgetZIndexes[placement.id]" :desktopWidth="desktopSize.width" :desktopHeight="desktopSize.height"
						:highlighted="highlightedWidgetID === placement.id" :localization="localization"
						:cellArea="widgetCellLayout.areas[placement.id] || null"
						:concealed="!!hiddenWidgets[placement.id]"></wt-widget>
				</div>
				<!-- Windows stack inside this layer, so their ever-growing z-index
				     stays below pinned widgets, the Dock and the menus. -->
				<div id="window-layer">
					<wt-window v-for="appInstance in appInstances" :key="appInstance.id" :appInstance="appInstance" :localization="localization"></wt-window>
				</div>
			</main>
			<div id="dock-overlay" v-if="openDockAppID" @click="closeDockList"></div>

			<!-- Notification center: the notices kept for the user, newest
			     first, the same on every desktop. See lib/notifications.ts. -->
			<div id="notification-overlay" v-if="notificationCenterOpen"
				@click="closeNotificationCenter" @contextmenu.prevent="closeNotificationCenter"></div>
			<aside id="notification-center" v-if="notificationCenterOpen">
				<div class="notification-center-header">
					<span class="notification-center-title">{{ t('webtop.notifications.title') }}</span>
					<span class="flex-grow-1"></span>
					<button type="button" class="notification-center-action" v-if="unreadNotificationCount > 0"
						@click="markAllNotificationsRead">{{ t('webtop.notifications.markAllRead') }}</button>
					<button type="button" class="notification-center-action" v-if="notifications.length > 0"
						@click="clearNotifications">{{ t('webtop.notifications.clear') }}</button>
				</div>
				<div class="notification-center-empty" v-if="notifications.length === 0">
					<i class="bi bi-bell-slash"></i>
					<span>{{ t('webtop.notifications.empty') }}</span>
				</div>
				<div class="notification-list" v-else>
					<div v-for="n in notifications" :key="n.id" class="notification-item"
						:class="{ unread: !n.read, openable: !!noticeApp(n) }" @click="openNotification(n)">
						<div class="notification-icon">
							<img v-if="noticeAppIconURL(n)" :src="noticeAppIconURL(n)">
							<i v-else class="bi" :class="noticeIcon(n)"></i>
						</div>
						<div class="notification-text">
							<div class="notification-title text-truncate">{{ noticeText(n, 'title') }}</div>
							<div class="notification-body" v-if="noticeText(n, 'message')">{{ noticeText(n, 'message') }}</div>
							<div class="notification-actions" v-if="noticeActions(n).length">
								<button v-for="(a, i) in noticeActions(n)" :key="i" type="button" class="notification-action"
									:class="a.style ? 'is-' + a.style : ''" @click.stop="runNoticeAction(n, a)">{{ noticeActionLabel(n, a) }}</button>
							</div>
							<div class="notification-time">{{ noticeTime(n) }}</div>
						</div>
						<button type="button" class="notification-remove" :title="t('webtop.notifications.dismiss')"
							@click.stop="removeNotification(n)"><i class="bi bi-x-lg"></i></button>
					</div>
				</div>
			</aside>
			<!-- Context Menu -->
			<div id="context-menu-overlay" v-if="contextMenu.visible" :class="{ 'over-dialog': contextMenu.overDialog }" @click="hideContextMenu" @contextmenu.prevent="hideContextMenu"></div>
			<div id="context-menu" v-if="contextMenu.visible"
				:class="{ 'swatch-grid': contextMenu.variant === 'swatch-grid', 'over-dialog': contextMenu.overDialog }"
				:style="contextMenu.variant === 'swatch-grid'
					? { left: contextMenu.x + 'px', top: contextMenu.y + 'px', gridTemplateColumns: 'repeat(' + contextMenu.columns + ', 1fr)' }
					: { left: contextMenu.x + 'px', top: contextMenu.y + 'px' }">
				<!-- Swatch-grid variant: a compact colour-picker grid. -->
				<template v-if="contextMenu.variant === 'swatch-grid'">
					<button v-for="(item, index) in contextMenu.items" :key="index"
						type="button" class="context-menu-swatch"
						:class="{ selected: item.selected, clear: !item.swatch }"
						:style="item.swatch ? { background: item.swatch } : {}"
						:title="item.label"
						@click="onContextMenuAction(item.id)">
						<i v-if="item.selected" class="bi bi-check-lg"></i>
						<i v-else-if="item.icon" :class="['bi', item.icon]"></i>
					</button>
				</template>
				<!-- List variant: the standard vertical menu. -->
				<template v-else>
					<div v-for="(item, index) in contextMenu.items" :key="index">
						<div v-if="item.type === 'separator'" class="context-menu-separator"></div>
						<div v-else class="context-menu-item" :class="{ danger: item.danger, selected: item.selected, disabled: item.disabled }"
							:aria-disabled="item.disabled ? 'true' : null" @click="item.disabled || onContextMenuAction(item.id)">
							<span v-if="item.swatch" class="context-menu-color-dot" :style="{ background: item.swatch }"></span>
							<svg v-else-if="item.iconSvg" class="menu-icon-svg me-2"><use :href="item.iconSvg"></use></svg>
							<i v-else-if="item.icon" :class="['bi', item.icon, 'me-2']"></i>
							<span>{{ item.label }}</span>
							<i v-if="item.selected" class="bi bi-check-lg context-menu-check"></i>
						</div>
					</div>
				</template>
			</div>

			<!-- App popup (iframe-escaping dropdown / menu) -->
			<div id="app-popup-overlay" v-if="popup.visible" tabindex="-1"
				@click="closePopup()" @contextmenu.prevent="closePopup()"
				@keydown.esc="closePopup()"></div>
			<div id="app-popup" v-if="popup.visible"
				:class="['placement-' + popup.placement, { 'swatch-grid': popup.variant === 'swatch-grid' }]"
				:style="popupStyle">
				<!-- Swatch-grid variant: a compact colour-picker grid. -->
				<template v-if="popup.variant === 'swatch-grid'">
					<button v-for="(item, i) in popup.items" :key="i"
						type="button" class="context-menu-swatch"
						:class="{ selected: item.selected, clear: !item.swatch }"
						:style="item.swatch ? { background: item.swatch } : {}"
						:title="item.label"
						@click="onPopupItemClick(item, i)">
						<i v-if="item.selected" class="bi bi-check-lg"></i>
						<i v-else-if="item.icon" :class="popupIconClass(item.icon)"></i>
					</button>
				</template>
				<template v-else-if="isPopupGrouped()">
					<div v-for="(group, gi) in popup.items" :key="'g' + gi" class="app-popup-group">
						<div class="app-popup-group-header">
							<span class="app-popup-group-label">
								<svg v-if="group.iconSvg" class="menu-icon-svg me-1"><use :href="group.iconSvg"></use></svg>
								<i v-else-if="group.icon" :class="[popupIconClass(group.icon), 'me-1']"></i>{{ group.label }}
							</span>
							<span v-if="group.info" class="app-popup-group-info">{{ group.info }}</span>
							<button v-if="group.headerAction" type="button"
								class="app-popup-group-action"
								:class="{ danger: group.headerAction.danger }"
								:title="group.headerAction.title || group.headerAction.label || ''"
								@click.stop="onPopupGroupActionClick(group, group.headerAction)">
								<svg v-if="group.headerAction.iconSvg" class="menu-icon-svg" :class="group.headerAction.label ? 'me-1' : ''"><use :href="group.headerAction.iconSvg"></use></svg>
								<i v-else-if="group.headerAction.icon" :class="[group.headerAction.icon, group.headerAction.label ? 'me-1' : '']"></i>
								<span v-if="group.headerAction.label">{{ group.headerAction.label }}</span>
							</button>
						</div>
						<div v-if="group.items.length === 0 && group.emptyMessage" class="app-popup-group-empty">
							{{ group.emptyMessage }}
						</div>
						<div v-for="(item, i) in group.items" :key="gi + '-' + i"
							class="app-popup-item"
							:class="{ selected: item.selected, highlighted: item.highlighted, danger: item.danger, disabled: item.disabled, 'has-actions': item.actions && item.actions.length > 0 }"
							@click="onPopupItemClick(item, i)">
							<span v-if="item.swatch" class="context-menu-color-dot app-popup-item-swatch" :style="{ background: item.swatch }"></span>
							<svg v-else-if="item.iconSvg" class="app-popup-item-icon-svg"><use :href="item.iconSvg"></use></svg>
							<i v-else-if="item.icon" :class="[popupIconClass(item.icon), 'app-popup-item-icon']"></i>
							<div class="app-popup-item-body">
								<span class="app-popup-item-label">{{ item.label }}</span>
								<span v-if="item.description" class="app-popup-item-desc">{{ item.description }}</span>
							</div>
							<i v-if="item.selected" class="bi bi-check-lg app-popup-item-check"></i>
							<div v-if="item.actions && item.actions.length > 0" class="app-popup-item-actions">
								<button v-for="act in item.actions" :key="act.id" type="button"
									class="app-popup-item-action-btn"
									:class="{ danger: act.danger, 'show-on-hover': act.showOnHover }"
									:title="act.title || ''"
									@click.stop="onPopupItemActionClick(item, i, act)">
									<svg v-if="act.iconSvg" class="menu-icon-svg"><use :href="act.iconSvg"></use></svg>
									<i v-else :class="act.icon"></i>
								</button>
							</div>
						</div>
					</div>
				</template>
				<template v-else>
					<div v-for="(item, i) in popup.items" :key="i">
						<div v-if="item.type === 'separator'" class="context-menu-separator"></div>
						<div v-else
							class="app-popup-item"
							:class="{ selected: item.selected, highlighted: item.highlighted, danger: item.danger, disabled: item.disabled, 'has-actions': item.actions && item.actions.length > 0 }"
							@click="onPopupItemClick(item, i)">
							<span v-if="item.swatch" class="context-menu-color-dot app-popup-item-swatch" :style="{ background: item.swatch }"></span>
							<svg v-else-if="item.iconSvg" class="app-popup-item-icon-svg"><use :href="item.iconSvg"></use></svg>
							<i v-else-if="item.icon" :class="[popupIconClass(item.icon), 'app-popup-item-icon']"></i>
							<div class="app-popup-item-body">
								<span class="app-popup-item-label">{{ item.label }}</span>
								<span v-if="item.description" class="app-popup-item-desc">{{ item.description }}</span>
							</div>
							<i v-if="item.selected" class="bi bi-check-lg app-popup-item-check"></i>
							<div v-if="item.actions && item.actions.length > 0" class="app-popup-item-actions">
								<button v-for="act in item.actions" :key="act.id" type="button"
									class="app-popup-item-action-btn"
									:class="{ danger: act.danger, 'show-on-hover': act.showOnHover }"
									:title="act.title || ''"
									@click.stop="onPopupItemActionClick(item, i, act)">
									<svg v-if="act.iconSvg" class="menu-icon-svg"><use :href="act.iconSvg"></use></svg>
									<i v-else :class="act.icon"></i>
								</button>
							</div>
						</div>
					</div>
				</template>
			</div>
			<!-- Session: save + name dialog -->
			<div v-if="showSaveSessionOverlay" class="session-overlay">
				<div class="dialog-frame" style="max-width: 30rem;">
					<div class="island p-2">
						<div class="dialog-header">
							<h3>{{ t('webtop.session.save.title') }}</h3>
						</div>
						<div class="dialog-body">
							<div class="mb-3">{{ t('webtop.session.save.desc') }}</div>
							<label class="dialog-label">{{ t('webtop.session.save.nameLabel') }}</label>
							<input v-model="sessionNameInput" type="text" class="wt w-100" ref="sessionNameField" :placeholder="t('webtop.session.save.namePlaceholder')">
							<div v-if="sessionSaveError" class="session-error mt-2">{{ sessionSaveError }}</div>
						</div>
						<div class="dialog-footer">
							<button class="wt" @click="cancelSaveSession">{{ t('common.cancel') }}</button>
							<button class="wt wt-primary" :disabled="sessionSaving" @click="confirmSaveSession">
								<template v-if="sessionSaveSignsOut"><i class="bi bi-box-arrow-left me-2"></i>{{ t('webtop.session.save.confirm') }}</template>
								<template v-else><i class="bi bi-floppy me-2"></i>{{ t('common.save') }}</template>
							</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Session: picker (startup, and "Restore session" of the start menu) -->
			<div v-if="showSessionPicker" class="session-overlay">
				<div class="dialog-frame" style="max-width: 32rem;">
					<div class="island p-2">
						<div class="dialog-header">
							<h3>{{ t('webtop.session.restore.title') }}</h3>
						</div>
						<div class="dialog-body">
							<div v-if="sessionPickerAtStartup" class="mb-3">{{ t('webtop.session.restore.desc') }}</div>
							<div v-else-if="sessionPickerList.length === 0">{{ t('webtop.session.restore.empty') }}</div>
							<div v-else class="mb-3">{{ t('webtop.session.restore.closes') }}</div>
							<div v-if="sessionPickerList.length > 0" class="session-list">
								<div v-for="s in sessionPickerList" :key="s.id"
									class="session-item" :class="{ selected: selectedSessionID === s.id }"
									@click="selectSession(s.id)">
									<div class="text-truncate">{{s.displayName}}</div>
									<div class="small">{{formatDate(s.savedAt)}}</div>
								</div>
							</div>
						</div>
						<div class="dialog-footer">
							<button class="wt" @click="skipSessionRestore">{{ sessionPickerAtStartup ? t('webtop.session.restore.fresh') : t('common.cancel') }}</button>
							<span class="flex-grow-1"><!-- spacer --></span>
							<button class="wt wt-primary" :disabled="!selectedSessionID" @click="restoreSelectedSession"><i class="bi bi-clock-history me-2"></i>{{ t('webtop.session.restore.confirm') }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Session: restoring overlay -->
			<div v-if="restoringSession" class="session-overlay">
				<div class="session-restoring">{{ t('webtop.session.restoring') }}</div>
			</div>

			<!-- Desktop upload progress dialog (uploads / paste / Content Browser drops / deletes) -->
			<div v-if="desktopUploadMonitor && !desktopConflictDialog.visible" class="session-overlay">
				<div class="dialog-frame" style="max-width: 30rem;">
					<div class="island p-2">
						<div class="dialog-body d-flex flex-column align-items-center text-center">
							<span class="loader"></span>
							<div class="mt-4 w-100 text-truncate" :title="desktopUploadMonitor.target?.currentFile">{{ desktopUploadMonitor.target?.currentFile }}</div>
							<div class="desktop-upload-progress mt-2">
								<div class="desktop-upload-progress-bar" :style="{ width: (desktopUploadMonitor.target?.progressPercent || 0) + '%' }"></div>
							</div>
							<div v-if="desktopErrorMessage" class="desktop-upload-error mt-3"><i class="bi bi-exclamation-circle me-1"></i>{{ desktopErrorMessage }}</div>
						</div>
						<div class="dialog-footer justify-content-center">
							<button v-if="desktopErrorMessage" type="button" class="wt" @click="closeDesktopUpload">{{ t('common.close') }}</button>
							<button v-else type="button" class="wt" :disabled="desktopUploadMonitor.isCanceled" @click="desktopUploadMonitor.cancel()">{{ desktopUploadMonitor.isCanceled ? t('webtop.progress.stopping') : t('common.cancel') }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Desktop conflict dialog (raised mid-upload when a file already exists) -->
			<div v-if="desktopConflictDialog.visible" class="session-overlay">
				<div class="dialog-frame" style="max-width: 30rem;">
					<div class="island p-2">
						<div class="dialog-header">
							<h3>{{ t('webtop.conflict.title') }}</h3>
						</div>
						<div class="dialog-body">
							<div class="mb-2">{{ t('webtop.conflict.exists') }}<br>{{ t('webtop.conflict.overwrite') }}</div>
							<div class="desktop-conflict-path text-break">{{ desktopUploadMonitor && desktopUploadMonitor.target.currentFile }}</div>
						</div>
						<div class="dialog-footer flex-wrap justify-content-center">
							<button class="wt" @click="onDesktopConflictAction('cancel')">{{ t('common.cancel') }}</button>
							<button class="wt" @click="onDesktopConflictAction('skip')">{{ t('common.no') }}</button>
							<button class="wt" @click="onDesktopConflictAction('skipAll')">{{ t('webtop.conflict.noToAll') }}</button>
							<button class="wt wt-primary" @click="onDesktopConflictAction('overwrite')">{{ t('common.yes') }}</button>
							<button class="wt wt-primary" @click="onDesktopConflictAction('overwriteAll')">{{ t('webtop.conflict.yesToAll') }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Desktop delete progress monitor (async path: folders / multi-select) -->
			<div v-if="desktopDeleteMonitor" class="session-overlay">
				<div class="dialog-frame" style="max-width: 30rem;">
					<div class="island p-2">
						<div class="dialog-body d-flex flex-column align-items-center text-center">
							<span v-if="desktopDeleteMonitor.status !== 'failed'" class="loader"></span>
							<i v-else class="bi bi-exclamation-circle-fill text-danger" style="font-size: 2rem;"></i>
							<div class="mt-4 w-100 text-truncate" :title="desktopDeleteMonitor.currentPath">{{ desktopDeleteMonitor.currentPath || t('webtop.progress.preparing') }}</div>
							<div class="mt-2">
								<span>{{ t('webtop.delete.itemsProgress', { processed: desktopDeleteMonitor.itemsProcessed, total: desktopDeleteMonitor.itemsTotal }) }}</span>
								<span v-if="desktopDeleteMonitor.itemsDeleted > 0" class="ms-2 text-muted">{{ t('webtop.delete.itemsDeleted', { count: desktopDeleteMonitor.itemsDeleted }) }}</span>
							</div>
							<div v-if="desktopDeleteMonitor.errorMessage" class="mt-3 text-danger">
								<i class="bi bi-exclamation-circle me-1"></i>{{ desktopDeleteMonitor.errorMessage }}
							</div>
						</div>
						<div class="dialog-footer justify-content-center">
							<button v-if="desktopDeleteMonitor.isFinished" type="button" class="wt" @click="closeDesktopDeleteMonitor">{{ t('common.close') }}</button>
							<button v-else type="button" class="wt" :disabled="desktopDeleteMonitor.isAborting" @click="requestDesktopDeleteAbort">{{ desktopDeleteMonitor.isAborting ? t('webtop.progress.stopping') : t('webtop.progress.stop') }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Desktop download: the ZIP of a folder or several items being made -->
			<div v-if="desktopArchiveMonitor" class="session-overlay">
				<div class="dialog-frame" style="max-width: 30rem;">
					<div class="island p-2">
						<div class="dialog-body d-flex flex-column align-items-center text-center">
							<span v-if="desktopArchiveMonitor.status !== 'failed'" class="loader"></span>
							<i v-else class="bi bi-exclamation-circle-fill text-danger" style="font-size: 2rem;"></i>
							<div class="mt-4 w-100 text-truncate">
								<template v-if="desktopArchiveMonitor.status === 'completed'">{{ t('webtop.download.downloading', { filename: desktopArchiveMonitor.filename }) }}</template>
								<template v-else-if="desktopArchiveMonitor.currentFile">{{ t('webtop.download.archiving', { file: desktopArchiveMonitor.currentFile }) }}</template>
								<template v-else>{{ t('webtop.download.preparing') }}</template>
							</div>
							<div class="mt-2">
								<span>{{ t('webtop.download.itemsProgress', { processed: desktopArchiveMonitor.itemsProcessed, total: desktopArchiveMonitor.itemsTotal }) }}</span>
								<span v-if="desktopArchiveMonitor.itemsArchived > 0" class="ms-2 text-muted">{{ t('webtop.download.itemsArchived', { count: desktopArchiveMonitor.itemsArchived }) }}</span>
							</div>
							<div v-if="desktopArchiveMonitor.errorMessage" class="mt-3 text-danger">
								<i class="bi bi-exclamation-circle me-1"></i>{{ desktopArchiveMonitor.errorMessage }}
							</div>
						</div>
						<div class="dialog-footer justify-content-center">
							<button v-if="desktopArchiveMonitor.isFinished" type="button" class="wt" @click="closeDesktopArchiveMonitor">{{ t('common.close') }}</button>
							<button v-else type="button" class="wt" :disabled="desktopArchiveMonitor.isAborting" @click="requestDesktopArchiveAbort">{{ desktopArchiveMonitor.isAborting ? t('webtop.progress.stopping') : t('webtop.progress.stop') }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- instance.open with choose: the apps that open the file, centred on the window that asked -->
			<div v-if="openChooser.visible" class="session-overlay open-chooser-overlay" @mousedown.self="cancelOpenChooser" @keydown="onOpenChooserKeydown">
				<div class="dialog-frame open-chooser" ref="openChooserFrame" :style="openChooser.style" role="dialog" aria-modal="true" :aria-label="t('webtop.open.choose.title')">
					<div class="island p-2">
						<div class="dialog-header">
							<h3>{{ t('webtop.open.choose.title') }}</h3>
						</div>
						<div class="dialog-body">
							<div class="mb-2 open-chooser-desc">{{ t('webtop.open.choose.desc', { name: openChooser.name }) }}</div>
							<div class="session-list open-chooser-list" ref="openChooserList" role="listbox" tabindex="0" :aria-activedescendant="openChooser.selectedId ? 'open-chooser-' + openChooser.selectedId : null">
								<div v-for="item in openChooser.items" :key="item.id" :id="'open-chooser-' + item.id"
									class="session-item open-chooser-item" :class="{ selected: openChooser.selectedId === item.id }"
									role="option" :aria-selected="openChooser.selectedId === item.id ? 'true' : 'false'"
									@click="openChooser.selectedId = item.id" @dblclick="confirmOpenChooser(item.id)">
									<img v-if="item.icon" class="open-chooser-icon" :src="item.icon" alt="">
									<i v-else class="bi bi-app open-chooser-icon"></i>
									<span class="text-truncate">{{ item.title }}</span>
								</div>
							</div>
						</div>
						<div class="dialog-footer">
							<button class="wt" @click="cancelOpenChooser">{{ t('common.cancel') }}</button>
							<button class="wt wt-primary" :disabled="!openChooser.selectedId" @click="confirmOpenChooser(openChooser.selectedId)">{{ t('webtop.open.choose.open') }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Desktop rename dialog -->
			<div v-if="desktopRenameDialog.visible" class="session-overlay">
				<div class="dialog-frame" style="max-width: 30rem;">
					<div class="island p-2">
						<div class="dialog-header">
							<h3>{{ t('webtop.rename.title') }}</h3>
						</div>
						<div class="dialog-body">
							<input type="text" class="wt w-100" ref="desktopRenameInput" v-model="desktopRenameDialog.newName" @keydown="onDesktopRenameKeydown" :disabled="desktopRenameDialog.isLoading" />
							<div v-if="desktopRenameDialog.errorMessage" class="text-danger mt-2">
								<i class="bi bi-exclamation-circle me-1"></i>{{ desktopRenameDialog.errorMessage }}
							</div>
						</div>
						<div class="dialog-footer">
							<button class="wt" @click="closeDesktopRenameDialog" :disabled="desktopRenameDialog.isLoading">{{ t('common.cancel') }}</button>
							<button class="wt wt-primary" @click="submitDesktopRename" :disabled="desktopRenameDialog.isLoading || !desktopRenameDialog.newName.trim()">
								<span v-if="desktopRenameDialog.isLoading" class="spinner-border spinner-border-sm me-1"></span>
								{{ t('webtop.rename.confirm') }}
							</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Desktop new folder dialog -->
			<div v-if="desktopNewFolderDialog.visible" class="session-overlay">
				<div class="dialog-frame" style="max-width: 30rem;">
					<div class="island p-2">
						<div class="dialog-header">
							<h3><i class="bi bi-folder-plus me-2"></i>{{ t('webtop.newFolder.title') }}</h3>
						</div>
						<div class="dialog-body">
							<input type="text" class="wt w-100" ref="desktopNewFolderInput" v-model="desktopNewFolderDialog.name" @keydown="onDesktopNewFolderKeydown" :disabled="desktopNewFolderDialog.isLoading" :placeholder="t('webtop.newFolder.name')" />
							<div v-if="desktopNewFolderNameExists" class="text-danger mt-2">{{ t('webtop.newFolder.nameExists') }}</div>
							<div v-if="desktopNewFolderDialog.errorMessage" class="text-danger mt-2">
								<i class="bi bi-exclamation-circle me-1"></i>{{ desktopNewFolderDialog.errorMessage }}
							</div>
						</div>
						<div class="dialog-footer">
							<button class="wt" @click="closeDesktopNewFolderDialog" :disabled="desktopNewFolderDialog.isLoading">{{ t('common.cancel') }}</button>
							<button class="wt wt-primary" @click="submitDesktopNewFolder" :disabled="desktopNewFolderDialog.isLoading || !desktopNewFolderDialog.name.trim() || desktopNewFolderNameExists">
								<span v-if="desktopNewFolderDialog.isLoading" class="spinner-border spinner-border-sm me-1"></span>
								{{ t('webtop.newFolder.confirm') }}
							</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Desktop new file dialog -->
			<div v-if="desktopNewFileDialog.visible" class="session-overlay">
				<div class="dialog-frame" style="max-width: 32rem;">
					<div class="island p-2">
						<div class="dialog-header">
							<h3><i class="bi bi-file-earmark-plus me-2"></i>{{ t('webtop.newFile.title') }}</h3>
						</div>
						<div class="dialog-body">
							<div class="mb-3">
								<label class="dialog-label">{{ t('webtop.newFile.name') }}</label>
								<input type="text" class="wt w-100" ref="desktopNewFileInput" v-model="desktopNewFileDialog.name" @keydown="onDesktopNewFileKeydown" :disabled="desktopNewFileDialog.isLoading" :placeholder="t('webtop.newFile.namePlaceholder')" />
								<div v-if="desktopNewFileNameExists" class="text-danger mt-1">{{ t('webtop.newFile.nameExists') }}</div>
							</div>
							<div>
								<label class="dialog-label">{{ t('webtop.newFile.type') }}</label>
								<div class="wt-select" :class="{ disabled: desktopNewFileDialog.isLoading }">
									<button type="button" class="wt-select-trigger" @click.stop="openDesktopNewFileTypeMenu(event)" :disabled="desktopNewFileDialog.isLoading">
										<span class="wt-select-value">{{ desktopFileTypeLabel(desktopNewFileType()) }}</span>
										<i class="bi bi-chevron-down wt-select-chevron"></i>
									</button>
								</div>
							</div>
							<div v-if="desktopNewFileDialog.errorMessage" class="text-danger mt-2">
								<i class="bi bi-exclamation-circle me-1"></i>{{ desktopNewFileDialog.errorMessage }}
							</div>
						</div>
						<div class="dialog-footer">
							<button class="wt" @click="closeDesktopNewFileDialog" :disabled="desktopNewFileDialog.isLoading">{{ t('common.cancel') }}</button>
							<button class="wt wt-primary" @click="submitDesktopNewFile" :disabled="desktopNewFileDialog.isLoading || !desktopNewFileDialog.name.trim() || desktopNewFileNameExists">
								<span v-if="desktopNewFileDialog.isLoading" class="spinner-border spinner-border-sm me-1"></span>
								{{ t('webtop.newFile.confirm') }}
							</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Desktop delete confirmation dialog -->
			<div v-if="desktopDeleteDialog.visible" class="session-overlay">
				<div class="dialog-frame" style="max-width: 30rem;">
					<div class="island p-2">
						<div class="dialog-header">
							<h3><i class="bi bi-exclamation-triangle-fill text-warning me-2"></i>{{ t('webtop.delete.confirmTitle') }}</h3>
						</div>
						<div class="dialog-body">
							<div class="mb-3">
								<span v-if="desktopDeleteDialog.items.length === 1">
									{{ t('webtop.delete.confirmOne', { name: desktopDeleteDialog.items[0].name }) }}
								</span>
								<span v-else>
									{{ t('webtop.delete.confirmMany', { count: desktopDeleteDialog.items.length }) }}
								</span>
							</div>
							<div v-if="desktopDeleteDialog.items.length > 1" class="delete-items-list mb-3">
								<ul class="list-unstyled my-0">
									<li v-for="item in desktopDeleteDialog.items" :key="item.id" class="text-truncate">
										<i :class="[item.isCollection ? 'bi bi-folder-fill' : 'bi bi-file-earmark', 'me-1']"></i>{{ item.name }}
									</li>
								</ul>
							</div>
						</div>
						<div class="dialog-footer">
							<button class="wt" @click="closeDesktopDeleteDialog">{{ t('common.cancel') }}</button>
							<button class="wt wt-danger" @click="submitDesktopDelete">{{ t('common.delete') }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Widget picker: "Add Widget…" on the desktop background -->
			<div v-if="widgetPicker.visible" class="session-overlay" @click="closeWidgetPicker">
				<div class="dialog-frame" style="max-width: 34rem;" @click.stop>
					<div class="island p-2">
						<div class="dialog-header">
							<h3>{{ t('webtop.widget.picker.title') }}</h3>
						</div>
						<div class="dialog-body">
							<div v-if="widgetPicker.entries.length === 0" class="mb-3">{{ t('webtop.widget.picker.empty') }}</div>
							<div v-else class="widget-picker-grid">
								<button v-for="entry in widgetPicker.entries" :key="entry.key" type="button" class="widget-picker-item"
									:disabled="entry.placed" @click="pickWidget(entry)">
									<img :src="iconURL(entry.app)">
									<span class="widget-picker-title text-truncate">{{ widgetTitle(entry.app, entry.widget) }}</span>
									<span class="widget-picker-app text-truncate">{{ entry.placed ? t('webtop.widget.picker.placed') : appTitle(entry.app) }}</span>
								</button>
							</div>
						</div>
						<div class="dialog-footer">
							<button class="wt" @click="closeWidgetPicker">{{ t('common.cancel') }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Desktop alert dialog (e.g. missing Desktop folder) -->
			<div v-if="desktopAlert.visible" class="session-overlay">
				<div class="dialog-frame" style="max-width: 30rem;">
					<div class="island p-2">
						<div class="dialog-header">
							<h3>{{desktopAlert.title}}</h3>
						</div>
						<div class="dialog-body">
							<div class="mb-3">{{desktopAlert.message}}</div>
						</div>
						<div class="dialog-footer">
							<button class="wt wt-primary" @click="closeDesktopAlert">{{ t('common.ok') }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- A question with buttons: an extension's (ctx.ask), or the shell's own -->
			<div v-if="desktopQuestion.visible && desktopQuestion.question" class="session-overlay desktop-question" @keydown="onDesktopQuestionKeydown">
				<div class="dialog-frame" ref="desktopQuestionFrame" style="max-width: 32rem;" role="dialog" aria-modal="true" tabindex="-1">
					<div class="island p-2">
						<div class="dialog-header" v-if="desktopQuestion.question.title">
							<h3><i v-if="desktopQuestion.question.icon" :class="['bi', desktopQuestion.question.icon, 'me-2']"></i>{{ desktopQuestion.question.title }}</h3>
						</div>
						<div class="dialog-body">
							<p class="mt-0" :class="{ 'mb-0': !desktopQuestion.question.detail }" style="white-space: pre-line;">{{ desktopQuestion.question.message }}</p>
							<p v-if="desktopQuestion.question.detail" class="text-muted small mb-0" style="white-space: pre-line;">{{ desktopQuestion.question.detail }}</p>
						</div>
						<div class="dialog-footer flex-wrap">
							<button v-for="button in desktopQuestion.question.buttons" :key="button.id" type="button"
								:class="['wt', button.danger ? 'wt-danger' : '', button.primary ? 'wt-primary' : '']"
								:disabled="button.disabled" :data-ext-button="button.id"
								@click="answerDesktopQuestion(button.id)">{{ button.label }}</button>
						</div>
					</div>
				</div>
			</div>

			<!-- Toasts: the latest notices, at the corner for a while (a
			     persistent one until its time is up). A click opens what the
			     notice is about; a button opens it the way the button says. -->
			<div id="toast-stack">
				<div v-for="n in toastNotifications()" :key="n.id" class="toast-card"
					:class="{ openable: !!noticeApp(n), 'is-ringing': n.data && n.data.sound === 'ring' }" @click="openNotification(n)">
					<div class="notification-icon">
						<img v-if="noticeAppIconURL(n)" :src="noticeAppIconURL(n)">
						<i v-else class="bi" :class="noticeIcon(n)"></i>
					</div>
					<div class="notification-text">
						<div class="notification-title text-truncate">{{ noticeText(n, 'title') }}</div>
						<div class="notification-body" v-if="noticeText(n, 'message')">{{ noticeText(n, 'message') }}</div>
						<div class="notification-actions" v-if="noticeActions(n).length">
							<button v-for="(a, i) in noticeActions(n)" :key="i" type="button" class="notification-action"
								:class="a.style ? 'is-' + a.style : ''" @click.stop="runNoticeAction(n, a)">{{ noticeActionLabel(n, a) }}</button>
						</div>
					</div>
					<button type="button" class="notification-remove" :title="t('webtop.notifications.dismiss')"
						@click.stop="dismissToast(n.id)"><i class="bi bi-x-lg"></i></button>
				</div>
			</div>

			<div id="dock" :class="{ hidden: dockHidden }">
				<div class="dock-entry" v-for="entry in dockEntries" :key="entry.app.id"
					@mouseenter="onDockEntryEnter(entry, event)" @mouseleave="onDockEntryLeave()">
					<img class="dock-icon" :src="iconURL(entry.app)" @click="dockIconClick(entry)">
					<span class="dock-count" v-if="entry.instances.length > 1">{{entry.instances.length > 9 ? '9+' : entry.instances.length}}</span>
				</div>
			</div>

			<!-- Rendered outside #dock so backdrop-filter can blur the
				 desktop/windows behind it (the dock's own transform +
				 backdrop-filter would otherwise isolate this element's
				 backdrop). Position is set inline by onDockEntryEnter. -->
			<div ref="dockPreview" class="dock-preview" :class="{ open: hoveredDockEntry !== null }"
				@mouseenter="onPreviewEnter()" @mouseleave="onDockEntryLeave()">
				<div class="dock-preview-card" :class="{ minimized: minimizedWindowIDs.indexOf(inst.id) !== -1 }"
					v-for="inst in (hoveredDockEntry ? hoveredDockEntry.instances : [])" :key="inst.id"
					@mouseenter="onPreviewItemEnter(inst)"
					@click.stop="dockItemClick(inst)">
					<div class="dock-preview-icon">
						<img :src="iconURL(hoveredDockEntry.app)">
						<span class="dock-preview-minimized-badge" v-if="minimizedWindowIDs.indexOf(inst.id) !== -1" :title="t('webtop.dock.minimized')"></span>
					</div>
					<div class="dock-preview-text">
						<div class="dock-preview-title text-truncate">{{ appTitle(hoveredDockEntry.app) }}</div>
						<div class="dock-preview-subtitle text-truncate" v-if="instanceSubtitle(inst)">{{instanceSubtitle(inst)}}</div>
					</div>
				</div>
			</div>
		</div>

		<!-- The sign-in is gone: sign in again in a popup, and the calls that
		     were waiting carry on. Outside #desktop so it does not depend on
		     the desktop's state. -->
		<div v-if="reauth.visible" class="session-overlay reauth-overlay">
			<div class="dialog-frame" style="max-width: 30rem;">
				<div class="island p-2">
					<div class="dialog-header">
						<h3>{{ t('webtop.reauth.title') }}</h3>
					</div>
					<div class="dialog-body">
						<div class="mb-3">{{ t('webtop.reauth.message') }}</div>
						<div class="mb-3" v-if="reauth.blocked">{{ t('webtop.reauth.blocked') }}</div>
					</div>
					<div class="dialog-footer">
						<button class="wt wt-primary" @click="signInAgain"><i class="bi bi-box-arrow-in-right me-2"></i>{{ t('webtop.reauth.signIn') }}</button>
					</div>
				</div>
			</div>
		</div>
	</div>

	<!-- Boot screen (displayed before the template is evaluated, placed outside of Framework) -->
	<div id="boot"><span class="loader"></span></div>

	<!-- Webtop JS (ichigo.js is bundled in webtop.js) -->
	<script type="module">
		import {Webtop} from './webtop.js?v=__BUILD_VERSION__';
		window.Webtop = new Webtop();
		window.Webtop.launch();
	</script>
</body>

</html>