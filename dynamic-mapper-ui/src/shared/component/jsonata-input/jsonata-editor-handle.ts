import type * as Monaco from 'monaco-editor';

/**
 * Holds the Monaco editor of a `d11r-jsonata-input` field (handed over through its `editorReady` prop) so a
 * host can insert text, for example a path picked in a template tree, at the cursor.
 */
export class JsonataEditorHandle {
  private editor?: Monaco.editor.IStandaloneCodeEditor;
  /** Before the user clicks into the field its caret sits at the start by default, which is not a choice. */
  private touched = false;

  /** Pass as the field's `editorReady` prop. */
  readonly editorReady = (editor: Monaco.editor.IStandaloneCodeEditor): void => {
    this.editor = editor;
    this.touched = false;
    editor.onDidFocusEditorText(() => (this.touched = true));
  };

  /** Inserts at the cursor and replaces a selection; appends while the user has not set a cursor. */
  insert(text: string): void {
    const editor = this.editor;
    const model = editor?.getModel();
    if (!editor || !model || !text || editor.getRawOptions().readOnly) return;
    const range = this.touched ? editor.getSelection() : model.getFullModelRange().collapseToEnd();
    if (!range) return;
    editor.executeEdits('insert-path', [{ range, text, forceMoveMarkers: true }]);
    editor.focus();
  }
}
