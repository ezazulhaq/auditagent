import { PrismLight as SyntaxHighlighter } from 'react-syntax-highlighter';
import { vscDarkPlus } from 'react-syntax-highlighter/dist/esm/styles/prism';
import apex from 'react-syntax-highlighter/dist/esm/languages/prism/apex';
import bash from 'react-syntax-highlighter/dist/esm/languages/prism/bash';
import c from 'react-syntax-highlighter/dist/esm/languages/prism/c';
import csharp from 'react-syntax-highlighter/dist/esm/languages/prism/csharp';
import css from 'react-syntax-highlighter/dist/esm/languages/prism/css';
import diff from 'react-syntax-highlighter/dist/esm/languages/prism/diff';
import docker from 'react-syntax-highlighter/dist/esm/languages/prism/docker';
import go from 'react-syntax-highlighter/dist/esm/languages/prism/go';
import hcl from 'react-syntax-highlighter/dist/esm/languages/prism/hcl';
import java from 'react-syntax-highlighter/dist/esm/languages/prism/java';
import javascript from 'react-syntax-highlighter/dist/esm/languages/prism/javascript';
import json from 'react-syntax-highlighter/dist/esm/languages/prism/json';
import jsx from 'react-syntax-highlighter/dist/esm/languages/prism/jsx';
import kotlin from 'react-syntax-highlighter/dist/esm/languages/prism/kotlin';
import markdown from 'react-syntax-highlighter/dist/esm/languages/prism/markdown';
import markup from 'react-syntax-highlighter/dist/esm/languages/prism/markup';
import python from 'react-syntax-highlighter/dist/esm/languages/prism/python';
import ruby from 'react-syntax-highlighter/dist/esm/languages/prism/ruby';
import rust from 'react-syntax-highlighter/dist/esm/languages/prism/rust';
import scala from 'react-syntax-highlighter/dist/esm/languages/prism/scala';
import sql from 'react-syntax-highlighter/dist/esm/languages/prism/sql';
import swift from 'react-syntax-highlighter/dist/esm/languages/prism/swift';
import tsx from 'react-syntax-highlighter/dist/esm/languages/prism/tsx';
import typescript from 'react-syntax-highlighter/dist/esm/languages/prism/typescript';
import yaml from 'react-syntax-highlighter/dist/esm/languages/prism/yaml';

const LANGUAGES = [
  [['apex'], apex],
  [['bash', 'sh', 'shell', 'zsh'], bash],
  [['c'], c],
  [['csharp', 'cs', 'dotnet'], csharp],
  [['css'], css],
  [['diff', 'patch'], diff],
  [['docker', 'dockerfile'], docker],
  [['go', 'golang'], go],
  [['hcl', 'terraform', 'tf'], hcl],
  [['java'], java],
  [['javascript', 'js', 'mjs', 'cjs'], javascript],
  [['json', 'jsonc'], json],
  [['jsx'], jsx],
  [['kotlin', 'kt'], kotlin],
  [['markdown', 'md'], markdown],
  [['markup', 'html', 'xml', 'svg'], markup],
  [['python', 'py'], python],
  [['ruby', 'rb'], ruby],
  [['rust', 'rs'], rust],
  [['scala'], scala],
  [['sql'], sql],
  [['swift'], swift],
  [['tsx'], tsx],
  [['typescript', 'ts'], typescript],
  [['yaml', 'yml'], yaml],
];

for (const [names, grammar] of LANGUAGES) {
  for (const name of names) {
    SyntaxHighlighter.registerLanguage(name, grammar);
  }
}

/**
 * Shared PrismLight syntax highlighter registered only with AuditAgent's supported
 * languages/configs. Avoids bundling all ~290 Prism grammars on initial load.
 */
export function SyntaxCode({ language = 'text', style = vscDarkPlus, children, ...props }) {
  const normalizedLanguage = typeof language === 'string' ? language.toLowerCase() : 'text';
  return (
    <SyntaxHighlighter language={normalizedLanguage} style={style} {...props}>
      {children}
    </SyntaxHighlighter>
  );
}
