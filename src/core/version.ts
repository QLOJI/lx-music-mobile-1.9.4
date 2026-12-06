import type { InitState } from '@/store/version/state'

// 软件更新功能已整体关闭：不再检查版本、不再弹出更新窗口、不再下载安装包。
const noop = () => {}

export const showModal = noop

export const hideModal = (_componentId: string) => {}

export const checkUpdate = async() => {}

export const downloadUpdate = noop

export const setIgnoreVersion = (_version: InitState['ignoreVersion']) => {}
